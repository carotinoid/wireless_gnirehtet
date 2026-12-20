package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// Adapted from carotinoid/wireless_gnirehtet's Classic PacketBatcher.
// One sender per authenticated RFCOMM socket. The sole producer can reuse
// its TUN/relay packet as soon as enqueue returns. No I/O under the queue lock.
internal class ClassicBatcher(
    private val host: Boolean,
    private val send: (ByteArray, Int, Int, Int) -> Unit,
    private val failure: (Exception) -> Unit
) : Closeable {
    private companion object {
        // Four typical 990-byte RFCOMM frames including the WGB2 length and tag.
        const val BATCH = 4 * 990 - BluetoothProtocol.RECORD_OVERHEAD
        const val COALESCE_NS = 1_500_000L
    }

    private val lock = Object()
    private var staging = ByteArray(65535)
    private var sending = ByteArray(staging.size)
    private var staged = 0
    private var deadline = 0L
    private var flush = false
    @Volatile private var closed = false

    init {
        thread(name = "WGNI RFCOMM batch", isDaemon = true) { loop() }
    }

    fun enqueue(packet: ByteArray, size: Int, relay: BluetoothRelay? = null) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = host && size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        val count = if (ack && relay != null) relay.appendAcks(packet, size) else size
        synchronized(lock) {
            while (!closed && staged + count > staging.size) {
                flush = true
                lock.notifyAll()
                lock.wait()
            }
            if (closed) return
            if (staged == 0) deadline = System.nanoTime() + COALESCE_NS
            packet.copyInto(staging, staged, 0, count)
            staged += count
            // Never wait to fill an ACK group. The relay reader already
            // collected complete ACKs from its in-memory read-ahead buffer.
            if (ack || staged >= BATCH) flush = true
            if (staged == count || flush) lock.notifyAll()
        }
    }

    private fun loop() {
        try {
            while (!closed) {
                val total = synchronized(lock) {
                    // Only delay the start of an idle burst. When a write was
                    // slow, send the pending buffer immediately on its return.
                    val idle = staged == 0
                    while (!closed && staged == 0) lock.wait()
                    while (idle && !closed && !flush) {
                        val left = deadline - System.nanoTime()
                        if (left <= 0) break
                        lock.wait(left / 1_000_000, (left % 1_000_000).toInt())
                    }
                    if (closed) return
                    val swap = sending
                    sending = staging
                    staging = swap
                    val bytes = staged
                    staged = 0
                    flush = false
                    lock.notifyAll()
                    bytes
                }
                drain(total)
            }
        } catch (e: Exception) {
            if (!closed) {
                close()
                failure(e)
            }
        }
    }

    private fun drain(total: Int) {
        var offset = 0
        while (!closed && offset < total) {
            var end = offset
            var ackRunBytes = 0
            var saved = 0
            while (end < total) {
                val n = Frames.completeSize(sending, end, total)
                if (n == 0) throw IOException("Invalid IPv4 frame")
                // An oversized packet travels intact and alone.
                if (end != offset && end + n - offset > BATCH) break
                // Keep queued data and ACKs in order in the same record.
                // Bound and count only consecutive pure ACKs from the relay.
                if (host && n == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(sending, end)) {
                    if (ackRunBytes >= BluetoothRelay.CLASSIC_ACK_LIMIT) break
                    if (ackRunBytes > 0) saved += BluetoothProtocol.RECORD_OVERHEAD
                    ackRunBytes += n
                } else ackRunBytes = 0
                end += n
            }
            if (!closed) send(sending, offset, end - offset, saved)
            offset = end
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }
}
