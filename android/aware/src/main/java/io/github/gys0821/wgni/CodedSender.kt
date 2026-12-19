package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// Local latency from admission attempt (including backpressure) through a
// completed peer write. No addresses or packet contents leave the sender.
internal data class AckDelay(
    val count: Long, val prioritized: Long, val p95Ms: Long, val p99Ms: Long, val maxMs: Long
) {
    companion object {
        const val WINDOW = 256
    }
}

internal class AckDelays {
    private val recent = LongArray(AckDelay.WINDOW)
    private var count = 0L
    private var prioritized = 0L
    private var max = 0L

    @Synchronized fun record(ms: Long, acks: Int, priority: Boolean) {
        repeat(acks) { recent[(count++ % recent.size).toInt()] = ms }
        if (priority) prioritized += acks
        max = maxOf(max, ms)
    }

    // Only sort when diagnostics are requested, never on the packet path.
    @Synchronized fun sample(): AckDelay? {
        if (count == 0L) return null
        val sorted = recent.copyOf(minOf(count, recent.size.toLong()).toInt())
        sorted.sort()
        fun percentile(p: Int) = sorted[(sorted.size * p - 1) / 100]
        return AckDelay(count, prioritized, percentile(95), percentile(99), max)
    }
}

// One producer (A's relay or B's TUN) and one writer per active CoC. Only
// complete plaintext packets can change order. PeerWire still arbitrates
// controls at every record boundary and owns the encrypted stream.
internal class CodedSender(
    host: Boolean,
    private val send: (packet: ByteArray, size: Int, saved: Int) -> Int,
    private val failure: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    maxTx: Int? = null
) : Closeable {
    private companion object {
        const val MAX_PENDING = 32
        const val MAX_BYTES = 32 * 1024
        const val MAX_REPLY_CREDIT = 256
    }

    private class Packet(val bytes: ByteArray, val acks: Int, val ready: Long, val reply: Boolean)
    private val lock = Object()
    private val queue = ArrayList<Packet>(MAX_PENDING)
    private var queuedBytes = 0
    @Volatile private var closed = false
    private val download = if (host) CodedTcp(maxTx, clock) else null
    private val queries = if (host) CodedDnsQueries(clock) else null
    // Only the writer spends or earns credit, in encrypted stream bytes.
    private var replyCredit = MAX_REPLY_CREDIT
    val tcpLimit get() = download?.limit
    @Volatile var splitPackets = 0L
        private set
    private val delays = AckDelays()
    fun ackDelay() = delays.sample()
    fun pending() = synchronized(lock) { queue.size }

    init {
        thread(name = "WGNI LE sender", isDaemon = true) {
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

    fun enqueue(packet: ByteArray, size: Int, relay: BluetoothRelay? = null) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        val ready = if (ack) clock() else 0L
        // Only the producer touches the relay's read-ahead buffer. Each ACK
        // group belongs to one flow and keeps the original order and bytes.
        val n = if (ack && download != null && relay != null) relay.appendAcks(packet, size) else size
        synchronized(lock) {
            // Match at arrival, before backpressure can let a future query
            // retroactively qualify an unsolicited response.
            val reply = queries != null && when (packet[9].toInt()) {
                6 -> size == 40 && packet[32].toInt() == 0x50 && packet[33].toInt() == 0x12
                17 -> queries.consume(packet, size)
                else -> false
            }
            // Keep one extra slot (at most 160 bytes) for an ACK already
            // read behind a full data queue. An oversized datagram can
            // always enter an empty queue and is never split here.
            while (!closed && queue.isNotEmpty() &&
                (queue.size >= MAX_PENDING || queuedBytes + n > MAX_BYTES)) {
                if (ack && queue.size <= MAX_PENDING && queuedBytes <= MAX_BYTES) break
                lock.wait()
            }
            if (closed) return
            queue.add(Packet(packet.copyOf(n), if (ack) n / size else 0, ready, reply))
            queuedBytes += n
            if (queue.size == 1) lock.notifyAll()
        }
    }

    private fun remove(index: Int): Packet {
        val packet = queue.removeAt(index)
        queuedBytes -= packet.bytes.size
        lock.notifyAll()
        return packet
    }

    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                while (!closed && queue.isEmpty()) lock.wait()
                if (closed) return
                remove(0)
            }
            if (next.acks > 0) {
                writeAcks(next, false)
                continue
            }
            val data = next.bytes
            // Pin the oldest data packet. Allow at most one priority record
            // before each write, even when new ACKs keep arriving.
            prioritize(data)
            if (download != null && data.size >= CodedTcp.MIN_SEGMENT) {
                val count = download.forward(data, data.size, { prioritize(data) }, ::writeData)
                if (count > 1) splitPackets++
            } else writeData(data, data.size)
        }
    }

    private fun writeData(packet: ByteArray, n: Int) {
        write(packet, n)
        replyCredit = minOf(MAX_REPLY_CREDIT, replyCredit + (n + BluetoothProtocol.RECORD_OVERHEAD) / 8)
    }

    private fun prioritize(active: ByteArray) {
        val next = synchronized(lock) {
            if (closed || queue.isEmpty() || !canIdentify(active)) return
            var reply = -1
            for (i in queue.indices) {
                val candidate = queue[i]
                // Unknown headers and fragments are FIFO barriers. For a
                // split packet the original flow stays active until its tail.
                if (!canIdentify(candidate.bytes)) break
                if (candidate.acks == 0 && (reply >= 0 || !candidate.reply ||
                    candidate.bytes.size + BluetoothProtocol.RECORD_OVERHEAD > replyCredit)) continue
                if (BluetoothRelay.sameFlow(active, candidate.bytes)) continue
                if ((0 until i).any { BluetoothRelay.sameFlow(queue[it].bytes, candidate.bytes) }) continue
                // Even a later eligible pure ACK wins this boundary.
                if (candidate.acks > 0) return@synchronized remove(i)
                reply = i
            }
            if (reply < 0) return
            remove(reply)
        }
        if (next.acks > 0) writeAcks(next, true)
        else {
            write(next.bytes, next.bytes.size)
            replyCredit -= next.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
        }
    }

    private fun canIdentify(b: ByteArray): Boolean {
        if (b[0].toInt() != 0x45 || b[6].toInt() and 0xbf != 0 || b[7].toInt() != 0) return false
        return when (b[9].toInt()) {
            6 -> b.size >= 40 && ((b[32].toInt() and 0xf0) shr 2) in 20..(b.size - 20)
            17 -> b.size >= 28 && ((b[24].toInt() and 255) * 256 + (b[25].toInt() and 255)) == b.size - 20
            else -> false
        }
    }

    private fun writeAcks(packet: Packet, priority: Boolean) {
        write(packet.bytes, packet.bytes.size, (packet.acks - 1) * BluetoothProtocol.RECORD_OVERHEAD)
        delays.record((clock() - packet.ready).coerceAtLeast(0), packet.acks, priority)
    }

    private fun write(packet: ByteArray, n: Int, saved: Int = 0) {
        if (closed || send(packet, n, saved) == 0) {
            // PeerWire returns zero when a stop races the sender.
            close()
            throw IOException("Closed")
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            queries?.clear()
            queue.clear()
            queuedBytes = 0
            lock.notifyAll()
        }
    }
}
