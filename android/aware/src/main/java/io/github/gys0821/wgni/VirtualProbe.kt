package io.github.gys0821.wgni

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import android.system.StructPollfd
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

// Verify both directions of B's local test network. Never forward packets
// between this descriptor, the Internet and the Bluetooth VPN.
internal class VirtualProbe(
    private val network: Network,
    private val tun: ParcelFileDescriptor,
    private val protect: (DatagramSocket) -> Boolean
) : Closeable {
    private enum class State { IDLE, CHECKING, CLOSED }
    private val state = AtomicReference(State.IDLE)

    // Worker only. One deadline covers the full socket -> TUN -> socket trip.
    fun check() {
        if (!state.compareAndSet(State.IDLE, State.CHECKING)) throw IOException("Probe unavailable")
        try {
            val deadline = System.nanoTime() / 1_000_000 + 2_500
            val challenge = ByteArray(NONCE).also(SecureRandom()::nextBytes)
            DatagramSocket(null).use { socket ->
                network.bindSocket(socket)
                if (!protect(socket)) throw IOException("Probe protection failed")
                socket.bind(InetSocketAddress(local, 0))
                socket.connect(InetSocketAddress(peer, PORT))
                // On Android 11+ this duplicates the connected UDP descriptor.
                // Use nonblocking I/O on both endpoints, including sends.
                ParcelFileDescriptor.fromDatagramSocket(socket).use { udp ->
                    val client = nonblocking(udp.fileDescriptor)
                    val device = nonblocking(tun.fileDescriptor)
                    client.packet(challenge, deadline, write = true)
                    // One extra byte distinguishes an oversized datagram from
                    // one whose prefix happens to match the expected packet.
                    val frame = ByteArray(SIZE + 1)
                    while (true) {
                        val length = device.packet(frame, deadline)
                        val response = reply(frame, length, socket.localPort, challenge) ?: continue
                        device.packet(response, deadline, write = true)
                        break
                    }
                    if (client.packet(frame, deadline) != NONCE ||
                        !challenge.contentEquals(frame.copyOf(NONCE))) throw IOException("Wrong probe reply")
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Local network probe failed", e)
        } finally {
            if (!state.compareAndSet(State.CHECKING, State.IDLE)) runCatching { tun.close() }
        }
    }

    private fun nonblocking(fd: FileDescriptor): FileDescriptor {
        val flags = Os.fcntlInt(fd, F_GETFL, 0)
        if (flags and O_NONBLOCK == 0) Os.fcntlInt(fd, F_SETFL, flags or O_NONBLOCK)
        return fd
    }

    private fun FileDescriptor.packet(bytes: ByteArray, deadline: Long, write: Boolean = false): Int {
        val poll = StructPollfd().also {
            it.fd = this
            it.events = (if (write) POLLOUT else POLLIN).toShort()
        }
        val descriptors = arrayOf(poll)
        while (state.get() == State.CHECKING && !Thread.currentThread().isInterrupted) {
            val remaining = deadline - System.nanoTime() / 1_000_000
            if (remaining <= 0) throw SocketTimeoutException("Local network probe timed out")
            try {
                if (Os.poll(descriptors, minOf(remaining, 100L).toInt()) == 0) continue
                val events = poll.revents.toInt()
                if (events and (POLLERR or POLLHUP or POLLNVAL) != 0) throw IOException("Probe path lost")
                if (events and poll.events.toInt() == 0 || state.get() != State.CHECKING) continue
                val size = if (write) Os.write(this, bytes, 0, bytes.size) else Os.read(this, bytes, 0, bytes.size)
                if (size <= 0 || (write && size != bytes.size)) throw IOException("Incomplete probe packet")
                return size
            } catch (e: ErrnoException) {
                if (e.errno != EINTR && e.errno != EAGAIN) throw e
            }
        }
        throw IOException("Probe cancelled")
    }

    override fun close() {
        // A running check releases the descriptor itself, at most one short
        // poll after cancellation. Never close an fd underneath poll/read.
        if (state.getAndSet(State.CLOSED) == State.IDLE) {
            thread(name = "WGNI probe close") { runCatching { tun.close() } }
        }
    }

    companion object {
        private const val PORT = 31419
        private const val NONCE = 16
        private const val SIZE = 20 + 8 + NONCE
        private val local = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        private val peer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))

        // Accept only the current connected socket's exact IPv4 UDP challenge.
        // No IP options, fragments, other applications or previous probes.
        fun reply(frame: ByteArray, size: Int, port: Int, challenge: ByteArray): ByteArray? {
            if (size != SIZE || size > frame.size || port !in 1..65535 || challenge.size != NONCE) return null
            val packet = ByteBuffer.wrap(frame)
            fun word(offset: Int) = packet.getShort(offset).toInt() and 0xffff
            if (frame[0].toInt() != 0x45 || word(2) != SIZE || word(6) and 0xbfff != 0 ||
                frame[8].toInt() == 0 || frame[9].toInt() != 17 ||
                !local.address.contentEquals(frame.copyOfRange(12, 16)) ||
                !peer.address.contentEquals(frame.copyOfRange(16, 20)) ||
                word(20) != port || word(22) != PORT || word(24) != SIZE - 20 ||
                !challenge.contentEquals(frame.copyOfRange(28, SIZE))) return null

            // All fields and payload have even lengths. Linux may put only the
            // pseudo-header sum in the UDP checksum field for offload.
            fun sum(start: Int, end: Int, seed: Int = 0): Int {
                var value = seed
                for (offset in start until end step 2) value += word(offset)
                while (value > 0xffff) value = (value and 0xffff) + (value ushr 16)
                return value
            }
            if (sum(0, 20) != 0xffff) return null
            val pseudo = sum(12, 20, 17 + SIZE - 20)
            val udp = word(26)
            if (udp != 0 && udp != pseudo && sum(20, SIZE, pseudo) != 0xffff) return null

            // Swapping address and port pairs preserves both sums. Supply a
            // complete UDP checksum even if the outgoing one was omitted.
            val answer = ByteBuffer.wrap(frame.copyOf(SIZE))
            peer.address.copyInto(answer.array(), 12)
            local.address.copyInto(answer.array(), 16)
            answer.putShort(20, PORT.toShort())
            answer.putShort(22, port.toShort())
            val checksum = sum(28, SIZE, sum(20, 26, pseudo)) xor 0xffff
            answer.putShort(26, (if (checksum == 0) 0xffff else checksum).toShort())
            return answer.array()
        }
    }
}
