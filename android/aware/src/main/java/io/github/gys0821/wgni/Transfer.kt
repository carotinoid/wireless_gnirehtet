package io.github.gys0821.wgni

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

// The upstream protocol starts with a 4-byte relay ID, then bare IPv4 packets.
// Validate lengths before forwarding a peer's stream to the local relay.
internal object Frames {
    private fun byte(b: Byte) = b.toInt() and 255
    private fun length(buf: ByteArray) = byte(buf[2]) * 256 + byte(buf[3])

    fun read(input: DataInputStream, buf: ByteArray): Int {
        input.readFully(buf, 0, 20)
        val size = length(buf)
        if (byte(buf[0]) shr 4 != 4 || size !in 20..buf.size) throw IOException("IPv4 length")
        input.readFully(buf, 20, size - 20)
        return size
    }

    // B supplies the VPN's DNS selection. A sees only the paired peer's IPv4
    // frames, so it independently checks the destination, protocol and port.
    fun allowed(buf: ByteArray, size: Int, selectedDns: List<ByteArray>? = null): Boolean {
        if (size !in 20..buf.size || size != length(buf) || byte(buf[0]) != 0x45) return false
        if (byte(buf[6]) and 0x3f != 0 || byte(buf[7]) != 0) return false
        when (byte(buf[9])) {
            6 -> if (size < 40 || (byte(buf[32]) shr 4) * 4 !in 20..(size - 20)) return false
            17 -> if (size < 28 || byte(buf[24]) * 256 + byte(buf[25]) != size - 20) return false
            else -> return false
        }
        val a = byte(buf[16])
        val b = byte(buf[17])
        if (!allowedDestination(a, b, byte(buf[18]), byte(buf[19]))) return false
        val privateOrShared = a == 10 || a == 100 && b in 64..127 ||
            a == 172 && b in 16..31 || a == 192 && b == 168
        if (!privateOrShared) return true
        return byte(buf[22]) == 0 && byte(buf[23]) == 53 &&
            (selectedDns == null || matchesAddress(buf, 16, selectedDns))
    }

    fun matchesAddress(packet: ByteArray, offset: Int, addresses: List<ByteArray>) =
        addresses.any { addr -> addr.size == 4 && addr.indices.all { packet[offset + it] == addr[it] } }

    // 10.0.0.2 is B's TUN address. gnirehtet maps 10.0.2.2 to A's loopback.
    fun allowedDestination(a: Int, b: Int, c: Int, d: Int) =
        a in 1..223 && a != 127 && !(a == 169 && b == 254) &&
            !(a == 10 && b == 0 && (c == 0 || c == 2) && d == 2)
}

internal class Transfer(
    private val protect: (Socket) -> Boolean,
    private val establish: () -> ParcelFileDescriptor?,
    private val active: () -> Unit,
    private val failure: (Fault, Exception?) -> Unit,
    private val dnsMonitor: DnsMonitor? = null
) : Closeable {
    private val workers = Executors.newFixedThreadPool(2)
    private val resources = mutableListOf<Closeable>()
    @Volatile private var closed = false

    @Synchronized private fun <T : Closeable> track(value: T): T {
        if (closed) {
            value.close()
            throw IOException("Closed")
        }
        resources.add(value)
        return value
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        dnsMonitor?.close()
        resources.forEach { runCatching { it.close() } }
        workers.shutdownNow()
    }

    // Each direction has its own state so failures on simultaneous reads and
    // writes are attributed to the operation that actually failed.
    private class Io(var step: Fault)

    private fun runIo(initial: Fault, block: Io.() -> Unit) {
        workers.execute {
            val io = Io(initial)
            try {
                io.block()
            } catch (e: Exception) {
                if (!closed) failure(io.step, e)
            }
        }
    }

    fun start(host: Boolean, network: Network, local: Inet6Address, peer: Inet6Address) {
        if (!host) {
            connect(InetSocketAddress(peer, DATA_PORT), network::bindSocket)
            return
        }
        runIo(Fault.LISTEN) {
            // Listen only on this Aware link's scoped address. Never open a LAN listener.
            val server = track(ServerSocket())
            server.reuseAddress = true
            server.bind(InetSocketAddress(local, DATA_PORT), 1)
            server.soTimeout = 15000
            step = Fault.ACCEPT
            val client = track(server.accept())
            server.close()
            step = Fault.PEER_CHECK
            if (client.inetAddress != peer) throw IOException("Wrong peer")
            client.tcpNoDelay = true
            bridge(client)
        }
    }

    internal fun connect(endpoint: InetSocketAddress, bind: (Socket) -> Unit) = runIo(Fault.NETWORK_BIND) {
        // Both network callbacks can arrive before A has opened its socket.
        for (attempt in 1..15) {
            step = Fault.NETWORK_BIND
            val socket = track(Socket())
            // Android creates a Socket's native descriptor lazily. Network.bindSocket
            // initializes it; VpnService.protect(Socket) only reads the existing fd.
            bind(socket)
            step = Fault.VPN_PROTECT
            if (!protect(socket)) {
                socket.close()
                if (!closed) failure(step, null)
                return@runIo
            }
            step = Fault.TCP_CONNECT
            try {
                socket.connect(endpoint, 1500)
            } catch (e: IOException) {
                socket.close()
                if (closed || attempt == 15) throw e
                Thread.sleep(300)
                continue
            }
            socket.tcpNoDelay = true
            receive(socket)
            return@runIo
        }
    }

    internal fun bridge(client: Socket, relayPort: Int = 31416) = runIo(Fault.RELAY_CONNECT) {
        val relay = track(Socket())
        relay.connect(InetSocketAddress("127.0.0.1", relayPort), 3000)
        relay.tcpNoDelay = true
        step = Fault.RELAY_ID
        relay.soTimeout = 5000
        val id = ByteArray(4)
        DataInputStream(relay.getInputStream()).readFully(id)
        relay.soTimeout = 0
        step = Fault.SEND_ID
        client.getOutputStream().write(id)
        active()
        runIo(Fault.RELAY_READ) {
            val input = relay.getInputStream()
            val buf = ByteArray(32768)
            while (!closed) {
                step = Fault.RELAY_READ
                val n = input.read(buf)
                if (n < 0) throw EOFException()
                step = Fault.PEER_WRITE
                client.getOutputStream().write(buf, 0, n)
            }
        }
        step = Fault.PEER_READ
        val input = DataInputStream(client.getInputStream())
        val out = relay.getOutputStream()
        val buf = ByteArray(65535)
        while (!closed) {
            step = Fault.PEER_READ
            val n = Frames.read(input, buf)
            if (Frames.allowed(buf, n)) {
                step = Fault.RELAY_WRITE
                out.write(buf, 0, n)
            }
        }
    }

    private fun Io.receive(socket: Socket) {
        step = Fault.RECEIVE_ID
        val input = DataInputStream(socket.getInputStream())
        socket.soTimeout = 8000
        input.readInt()
        socket.soTimeout = 0
        step = Fault.VPN_START
        val tun = track(establish() ?: throw IOException("VPN denied"))
        val fd = tun.fileDescriptor
        active()
        runIo(Fault.VPN_READ) {
            val output = socket.getOutputStream()
            val packet = ByteArray(65535)
            val poll = arrayOf(StructPollfd().apply {
                this.fd = tun.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            while (!closed) {
                step = Fault.VPN_READ
                val n = try {
                    if (Os.poll(poll, 500) == 0) continue
                    Os.read(fd, packet, 0, packet.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue
                    throw e
                }
                if (n <= 0) throw IOException("VPN closed")
                if (Frames.allowed(packet, n, dnsMonitor?.addresses.orEmpty())) {
                    step = Fault.PEER_WRITE
                    dnsMonitor?.observe(packet, n, reply = false)
                    output.write(packet, 0, n)
                }
            }
        }
        val buf = ByteArray(65535)
        while (!closed) {
            step = Fault.PEER_READ
            val n = Frames.read(input, buf)
            step = Fault.VPN_WRITE
            dnsMonitor?.observe(buf, n, reply = true)
            try {
                if (Os.write(fd, buf, 0, n) != n) throw IOException("Partial VPN packet")
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN) throw e
                // Non-blocking TUN queue full. Drop this packet without splitting it.
            }
        }
    }
}
