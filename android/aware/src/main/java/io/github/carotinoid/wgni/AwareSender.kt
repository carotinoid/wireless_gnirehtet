package io.github.carotinoid.wgni

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// Congestion-aware sender queue for Wi-Fi Aware's single TCP tunnel socket.
// When the outer link is healthy it forwards all packets with low latency.
// Under backpressure or stalled writes it sheds non-DNS UDP immediately and
// lets pure TCP ACKs, DNS queries/replies, and SYN/SYN-ACK pass other flows
// while strictly preserving per-flow packet order and FIFO barriers.
internal class AwareSender(
    private val host: Boolean,
    private val send: (packet: ByteArray, size: Int) -> Int,
    private val failure: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxPending: Int = MAX_PENDING,
    private val maxBytes: Int = MAX_BYTES,
    private val udpDropPackets: Int = UDP_DROP_PACKETS,
    private val udpDropBytes: Int = UDP_DROP_BYTES,
    private val udpDropWriteMs: Long = UDP_DROP_WRITE_MS,
    private val udpStaleMs: Long = UDP_STALE_MS
) : Closeable {
    companion object {
        const val MAX_PENDING = 64
        const val MAX_BYTES = 128 * 1024
        const val UDP_DROP_PACKETS = 16
        const val UDP_DROP_BYTES = 32 * 1024
        const val UDP_DROP_WRITE_MS = 100L
        const val UDP_STALE_MS = 500L
        private const val MAX_CREDIT = CodedDnsQueries.MAX_PACKET
        private const val MAX_SYN_CREDIT = 256
    }

    private enum class Kind { DATA, UDP, ACK, SYN_ACK, DNS }
    private class Packet(val bytes: ByteArray, val kind: Kind, val enqueuedAt: Long, val reserved: Boolean)

    private val lock = Object()
    private val queue = ArrayList<Packet>(maxPending + 2)
    private var queuedPackets = 0
    private var queuedBytes = 0
    private var writingSince = Long.MIN_VALUE
    @Volatile private var closed = false
    @Volatile var udpDropped = 0L
        private set

    private val queries = if (host) CodedDnsQueries(clock) else null
    private var credit = MAX_CREDIT
    private var synCredit = MAX_SYN_CREDIT

    fun pending() = synchronized(lock) { queue.size }

    init {
        thread(name = "WGNI Aware sender", isDaemon = true) {
            try {
                loop()
            } catch (e: Exception) {
                if (!closed) {
                    close()
                    failure(e)
                }
            }
        }
    }

    fun observeQuery(packet: ByteArray, size: Int) {
        if (queries == null || size !in 40..packet.size || packet[9].toInt() != 17) return
        synchronized(lock) {
            if (!closed) queries.observe(packet, size)
        }
    }

    fun enqueue(packet: ByteArray, size: Int) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        synchronized(lock) {
            if (closed) return
            val kind = classify(packet, size, ack)
            if (kind == Kind.UDP) {
                val now = clock()
                val stalled = writingSince != Long.MIN_VALUE && now - writingSince >= udpDropWriteMs
                if (stalled || queuedPackets >= udpDropPackets || queuedBytes + size > udpDropBytes) {
                    udpDropped++
                    return
                }
            }
            var reserved = false
            while (!closed && queue.isNotEmpty() && (queuedPackets >= maxPending || queuedBytes + size > maxBytes)) {
                if ((ack || kind == Kind.DNS) && queue.none { it.reserved && it.kind == kind }) {
                    reserved = true
                    break
                }
                lock.wait()
            }
            if (closed) return
            queue.add(Packet(packet.copyOf(size), kind, clock(), reserved))
            if (!reserved) {
                queuedPackets++
                queuedBytes += size
            }
            if (queue.size == 1) lock.notifyAll()
        }
    }

    // Must be called with lock held.
    private fun classify(packet: ByteArray, size: Int, ack: Boolean): Kind = when {
        ack -> Kind.ACK
        queries == null -> when {
            CodedDnsQueries.isQuery(packet, size) -> Kind.DNS
            packet[9].toInt() == 17 && isDnsPort53(packet, size, reply = false) -> Kind.DATA
            packet[9].toInt() == 17 -> Kind.UDP
            isTcpFlags(packet, size, 0x02) -> Kind.SYN_ACK
            else -> Kind.DATA
        }
        else -> when {
            packet[9].toInt() == 17 && queries.consume(packet, size) -> Kind.DNS
            packet[9].toInt() == 17 && isDnsPort53(packet, size, reply = true) -> Kind.DATA
            packet[9].toInt() == 17 -> Kind.UDP
            isTcpFlags(packet, size, 0x12) -> Kind.SYN_ACK
            else -> Kind.DATA
        }
    }

    private fun remove(index: Int): Packet {
        val packet = queue.removeAt(index)
        if (!packet.reserved) {
            queuedPackets--
            queuedBytes -= packet.bytes.size
        }
        lock.notifyAll()
        return packet
    }

    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                while (!closed && queue.isEmpty()) lock.wait()
                if (closed) return
                val item = remove(0)
                if (item.kind == Kind.UDP && clock() - item.enqueuedAt >= udpStaleMs) {
                    udpDropped++
                    return@synchronized null
                }
                item
            } ?: continue
            if (next.kind == Kind.ACK) {
                write(next.bytes, next.bytes.size)
                continue
            }
            val data = next.bytes
            prioritize(data, ackOnly = next.kind == Kind.DNS || next.kind == Kind.SYN_ACK)
            if (next.kind == Kind.UDP && synchronized(lock) {
                if (!closed && clock() - next.enqueuedAt >= udpStaleMs) {
                    udpDropped++
                    true
                } else false
            }) continue
            writeData(data, data.size)
        }
    }

    private fun writeData(packet: ByteArray, n: Int) {
        write(packet, n)
        val earned = n / 8
        credit = minOf(MAX_CREDIT, credit + earned)
        synCredit = minOf(MAX_SYN_CREDIT, synCredit + earned)
    }

    private fun prioritize(active: ByteArray, ackOnly: Boolean = false) {
        val next = synchronized(lock) {
            if (closed || queue.isEmpty() || !canIdentify(active)) return
            var reply = -1
            for (i in queue.indices) {
                val candidate = queue[i]
                // Unknown headers and fragments are FIFO barriers.
                if (!canIdentify(candidate.bytes)) break
                if (candidate.kind != Kind.ACK) {
                    if (ackOnly || reply >= 0 || candidate.kind == Kind.DATA || candidate.kind == Kind.UDP) continue
                    val cost = candidate.bytes.size
                    if (cost > credit || (candidate.kind == Kind.SYN_ACK && cost > synCredit)) continue
                }
                if (BluetoothRelay.sameFlow(active, candidate.bytes)) continue
                if ((0 until i).any { BluetoothRelay.sameFlow(queue[it].bytes, candidate.bytes) }) continue
                if (candidate.kind == Kind.ACK) return@synchronized remove(i)
                reply = i
            }
            if (reply < 0) return
            remove(reply)
        }
        if (next.kind == Kind.ACK) {
            write(next.bytes, next.bytes.size)
        } else {
            write(next.bytes, next.bytes.size)
            val cost = next.bytes.size
            credit -= cost
            synCredit = (synCredit - cost).coerceAtLeast(0)
        }
    }

    private fun write(packet: ByteArray, n: Int) {
        synchronized(lock) {
            if (closed) return
            writingSince = clock()
        }
        val written = try {
            send(packet, n)
        } finally {
            synchronized(lock) { writingSince = Long.MIN_VALUE }
        }
        if (closed || written == 0) {
            close()
            throw IOException("Closed")
        }
    }

    private fun word(b: ByteArray, at: Int) = ((b[at].toInt() and 255) shl 8) or (b[at + 1].toInt() and 255)

    private fun isDnsPort53(b: ByteArray, size: Int, reply: Boolean): Boolean =
        size >= 28 && b[0].toInt() == 0x45 && b[9].toInt() == 17 &&
            (b[6].toInt() and 0xbf) == 0 && b[7].toInt() == 0 &&
            word(b, 24) == size - 20 && word(b, if (reply) 20 else 22) == 53

    private fun isTcpFlags(b: ByteArray, size: Int, expectedFlags: Int): Boolean =
        size in 40..64 && b[0].toInt() == 0x45 && b[9].toInt() == 6 &&
            (b[6].toInt() and 0xbf) == 0 && b[7].toInt() == 0 &&
            ((b[32].toInt() and 0xf0) shr 2) in 20..(size - 20) &&
            (b[33].toInt() and 0x17) == expectedFlags

    private fun canIdentify(b: ByteArray): Boolean {
        if (b[0].toInt() != 0x45 || b[6].toInt() and 0xbf != 0 || b[7].toInt() != 0) return false
        return when (b[9].toInt()) {
            6 -> b.size >= 40 && ((b[32].toInt() and 0xf0) shr 2) in 20..(b.size - 20)
            17 -> b.size >= 28 && word(b, 24) == b.size - 20
            else -> false
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            queries?.clear()
            queue.clear()
            queuedPackets = 0
            queuedBytes = 0
            writingSince = Long.MIN_VALUE
            lock.notifyAll()
        }
    }
}
