package io.github.gys0821.wgni

import android.net.Network
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread

// The upstream protocol starts with a 4-byte relay ID, then bare IPv4 packets.
// Validate lengths before forwarding a peer's stream to the local relay.
internal object Frames {
    private fun byte(b: Byte) = b.toInt() and 255
    private fun length(buf: ByteArray, off: Int = 0) = byte(buf[off + 2]) * 256 + byte(buf[off + 3])

    fun frameSize(buf: ByteArray, off: Int, end: Int): Int {
        if (off < 0 || end > buf.size || end - off < 20) throw IOException("Invalid IPv4 frame")
        val first = byte(buf[off])
        val size = length(buf, off)
        if (first !in 0x45..0x4f || (first and 15) * 4 > size || size !in 20..(end - off)) {
            throw IOException("Invalid IPv4 frame")
        }
        return size
    }

    fun read(input: DataInputStream, buf: ByteArray): Int {
        input.readFully(buf, 0, 20)
        return readPayload(input, buf)
    }

    fun read(input: DataInputStream, buf: ByteArray, first: Int): Int {
        buf[0] = first.toByte()
        input.readFully(buf, 1, 19)
        return readPayload(input, buf)
    }

    private fun readPayload(input: DataInputStream, buf: ByteArray): Int {
        val size = length(buf)
        if (byte(buf[0]) shr 4 != 4 || size !in 20..buf.size) throw IOException("IPv4 length")
        input.readFully(buf, 20, size - 20)
        return size
    }

    // Private and CGNAT (Tailscale) destinations are forwarded on every port, so
    // the paired peer can reach whatever A's relay can reach, including A's VPN.
    fun allowed(buf: ByteArray, size: Int): Boolean {
        if (size !in 20..buf.size || size != length(buf) || byte(buf[0]) != 0x45) return false
        if (byte(buf[6]) and 0x3f != 0 || byte(buf[7]) != 0) return false
        when (byte(buf[9])) {
            6 -> if (size < 40 || (byte(buf[32]) shr 4) * 4 !in 20..(size - 20)) return false
            17 -> if (size < 28 || byte(buf[24]) * 256 + byte(buf[25]) != size - 20) return false
            else -> return false
        }
        return allowedDestination(byte(buf[16]), byte(buf[17]), byte(buf[18]), byte(buf[19]))
    }

    // 10.0.0.2 is B's TUN address. gnirehtet maps 10.0.2.2 to A's loopback.
    fun allowedDestination(a: Int, b: Int, c: Int, d: Int) =
        a in 1..223 && a != 127 && !(a == 169 && b == 254) &&
            !(a == 10 && b == 0 && (c == 0 || c == 2) && d == 2)

    // Prioritize pure TCP ACKs/SYNs (zero payload, not FIN/RST) and UDP/53 DNS
    // ahead of bulk data without reordering payload segments of a TCP flow.
    fun isUrgent(buf: ByteArray, size: Int): Boolean {
        if (size < 28 || size > SMALL_PACKET || byte(buf[0]) != 0x45) return false
        return when (byte(buf[9])) {
            6 -> size >= 40 && size == 20 + (byte(buf[32]) shr 4) * 4 && (byte(buf[33]) and 0x05) == 0
            17 -> (byte(buf[20]) == 0 && byte(buf[21]) == 53) || (byte(buf[22]) == 0 && byte(buf[23]) == 53)
            else -> false
        }
    }
}

// Enhanced links use WG01 unless the provider offers transport switching.
private const val WINDOW_HELLO = 0x57473031
private const val WINDOW_OFFERS = 0x57473032
private const val WINDOW_ACK = 1
private const val RELAY_PORT = 31416
// Coalesce queued Bluetooth IPv4 frames into one AES-GCM record (+18B overhead).
// Classic aligns with four 990B RFCOMM frames and pipelines up to 64KB;
// Coded stays near 1KB with 1-batch backpressure and ACK/SYN/DNS priority for low S=8 latency.
private const val CLASSIC_BATCH = 3942
private const val CODED_BATCH = 972
private const val SMALL_PACKET = 512
private const val CLASSIC_COALESCE_NS = 1_500_000L
private const val CODED_COALESCE_NS = 1_000_000L

// One transfer attempt. Byte counts include only complete IPv4 frames on the
// peer stream, excluding handshakes, record overhead and control signals.
internal data class TrafficSample(
    val sent: Long = 0,
    val received: Long = 0,
    val filtered: Long = 0,
    val dropped: Long = 0,
    val peerAgeMs: Long? = null,
    val dataAgeMs: Long? = null,
    val pings: Int = 0,
    val pongs: Int = 0,
    val tcpAttempts: Int = 0,
    val writeMs: Long = 0
)

internal class Transfer(
    private val protect: (Socket) -> Boolean,
    private val establish: () -> ParcelFileDescriptor?,
    private val active: () -> Unit,
    private val failure: (Fault, Exception?) -> Unit,
    private val dnsMonitor: DnsMonitor? = null,
    private val enhanced: Boolean = false,
    private val window: Long? = null,
    private val accepted: (Long) -> Unit = {},
    private val tunnel: TunnelSession? = null,
    private val checkQuality: () -> Unit = {},
    private val admit: () -> Boolean = { true },
    offers: Set<Transport> = emptySet(),
    private val onOffers: (Set<Transport>) -> Unit = {},
    private val onSwitch: (Transport) -> Unit = {},
    private val onRejected: (Transport) -> Unit = {}
) : Closeable {
    private val offers = offers.toSet()
    private val workers = Executors.newFixedThreadPool(2)
    private val resources = mutableListOf<Closeable>()
    private val vpn = tunnel ?: TunnelSession(::fail)
    private val attempt = vpn.attempt()
    @Volatile private var ended = false
    @Volatile private var wire: PeerWire? = null
    @Volatile private var batcher: PacketBatcher? = null
    private var batchLimit = 0
    private var batchCoded = false

    // Each field has a single writer. The UI can sample without acquiring any
    // socket or TUN locks, even if a packet has been blocked for several seconds.
    @Volatile private var sent = 0L
    @Volatile private var received = 0L
    @Volatile private var filtered = 0L
    @Volatile private var dropped = 0L
    @Volatile private var tcpAttempts = 0
    @Volatile private var lastData = Long.MIN_VALUE
    @Volatile private var writingSince = Long.MIN_VALUE
    private var nextDropNotice = Long.MIN_VALUE
    private fun nowMs() = System.nanoTime() / 1_000_000L

    fun sample(): TrafficSample {
        val peer = wire
        val now = nowMs()
        fun age(start: Long) = if (start == Long.MIN_VALUE) null else (now - start).coerceAtLeast(0)
        return TrafficSample(
            sent, received, filtered, dropped, peer?.lastResponseMs(), age(lastData),
            peer?.pings ?: 0, peer?.pongs ?: 0, tcpAttempts, age(writingSince) ?: 0L
        )
    }

    fun lastResponseMs(): Long? = wire?.lastResponseMs()

    fun requestSwitch(target: Transport) = !ended && wire?.requestSwitch(target) == true

    fun cancelSwitch(target: Transport) = !ended && wire?.cancelSwitch(target) == true

    fun confirmSwitch(target: Transport, done: () -> Unit) =
        !ended && wire?.answerSwitch(target) { if (!ended) done() } == true

    fun rejectSwitch(target: Transport) = !ended && wire?.answerSwitch(target, null) == true

    @Synchronized fun requestStop() {
        if (ended) return
        ended = true
        batcher?.close()
        wire?.requestStop()
    }

    // Socket closure, heartbeat expiry and a blocked writer can race. Report
    // just the first cause and suppress errors after a deliberate stop.
    @Synchronized private fun fail(fault: Fault, error: Exception? = null) {
        if (ended) return
        ended = true
        batcher?.close()
        failure(fault, error)
    }

    @Synchronized private fun activate(id: Long? = null) {
        if (ended) return
        id?.let(accepted)
        active()
    }

    @Synchronized private fun <T : Closeable> track(value: T): T {
        if (ended) {
            value.close()
            throw IOException("Closed")
        }
        resources.add(value)
        return value
    }

    @Synchronized override fun close() {
        if (workers.isShutdown) return
        ended = true
        dnsMonitor?.close()
        attempt.close()
        batcher?.close()
        wire?.close()
        resources.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        if (tunnel == null) vpn.close()
    }

    // The relay ID and window handshake are unbuffered. Only after both are
    // complete may heartbeat/control bytes appear between whole IPv4 packets.
    @Synchronized private fun startWire(stream: PeerStream, host: Boolean, methods: Set<Transport>) {
        if (ended) throw IOException("Closed")
        if (!enhanced) return
        val peer = PeerWire(stream, { fail(Fault.HEARTBEAT) }, { fail(Fault.PEER_WRITE, it) },
            onLate = checkQuality, host = host, offers = methods,
            onSwitch = { if (!ended) onSwitch(it) }, onRejected = { if (!ended) onRejected(it) })
        wire = peer
        // PeerWire owns closure, including a pending STOP.
        resources.remove(stream.socket)
        peer.start()
        if (batchLimit > 0) batcher = PacketBatcher(stream, batchLimit, batchCoded)
    }

    private fun tcp(socket: Socket): PeerStream {
        socket.keepAlive = true
        socket.tcpNoDelay = true
        runCatching {
            socket.sendBufferSize = 262144
            socket.receiveBufferSize = 262144
        }
        return PeerStream(socket)
    }

    private fun PeerStream.write(packet: ByteArray, size: Int) {
        val queue = batcher
        if (queue != null) queue.enqueue(packet, size)
        else writeChunk(packet, 0, size, batch = false)
    }

    private fun PeerStream.writeChunk(buf: ByteArray, off: Int, size: Int, batch: Boolean) {
        writingSince = nowMs()
        try {
            val peer = wire
            if (peer == null) output.write(buf, off, size)
            else if (batch) {
                if (!peer.writeBatch(buf, off, size)) return
            } else if (!peer.write(buf, size)) return
            sent += size
        } finally {
            writingSince = Long.MIN_VALUE
        }
    }

    // Classic pipelines up to 64KB and coalesces up to maxBatch for high RFCOMM
    // throughput. Coded bounds staging to one batch (maxBatch) to avoid
    // bufferbloat and prioritizes pure TCP ACKs/SYNs and UDP/53 DNS.
    private inner class PacketBatcher(
        private val peer: PeerStream,
        private val maxBatch: Int,
        private val coded: Boolean
    ) : Closeable {
        private val lock = Object()
        private var urgent = if (coded) ByteArray(65535) else ByteArray(0)
        private var staging = ByteArray(65535)
        private var sending = ByteArray(65535)
        private val stageLimit = if (coded) maxBatch else staging.size
        private val coalesceLimit = if (coded) minOf(SMALL_PACKET, maxBatch) else maxBatch
        private val coalesceNs = if (coded) CODED_COALESCE_NS else CLASSIC_COALESCE_NS
        private var urgentLen = 0
        private var staged = 0
        private var flushNow = false
        private var closed = false

        init {
            thread(name = "WGNI Batch", isDaemon = true) { loop() }
        }

        fun enqueue(packet: ByteArray, size: Int) {
            if (Frames.frameSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
            val priority = coded && Frames.isUrgent(packet, size)
            synchronized(lock) {
                if (priority) {
                    if (!closed && urgentLen > 0 && urgentLen + size > maxBatch) {
                        flushNow = true
                        lock.notifyAll()
                        while (!closed && urgentLen > 0 && urgentLen + size > maxBatch) lock.wait()
                    }
                    if (closed) return
                    val wasEmpty = urgentLen == 0 && staged == 0
                    packet.copyInto(urgent, urgentLen, 0, size)
                    urgentLen += size
                    if (wasEmpty || urgentLen >= coalesceLimit || urgentLen >= maxBatch) lock.notifyAll()
                } else {
                    if (!closed && staged > 0 && staged + size > stageLimit) {
                        flushNow = true
                        lock.notifyAll()
                        while (!closed && staged > 0 && staged + size > stageLimit) lock.wait()
                    }
                    if (closed) return
                    val wasEmpty = urgentLen == 0 && staged == 0
                    packet.copyInto(staging, staged, 0, size)
                    staged += size
                    if (wasEmpty || staged >= coalesceLimit) lock.notifyAll()
                }
            }
        }

        private fun loop() {
            var fromIdle = true
            try {
                while (true) {
                    val total: Int
                    synchronized(lock) {
                        while (!closed && urgentLen == 0 && staged == 0) {
                            fromIdle = true
                            lock.wait()
                        }
                        if (fromIdle && !closed && !flushNow &&
                            urgentLen + staged < coalesceLimit && urgentLen < maxBatch && staged < maxBatch) {
                            val deadline = System.nanoTime() + coalesceNs
                            while (!closed && !flushNow &&
                                urgentLen + staged < coalesceLimit && urgentLen < maxBatch && staged < maxBatch) {
                                val remain = deadline - System.nanoTime()
                                if (remain <= 0L) break
                                lock.wait(remain / 1_000_000L, (remain % 1_000_000L).toInt())
                            }
                        }
                        if (closed || (urgentLen == 0 && staged == 0)) return
                        if (urgentLen > 0) {
                            total = urgentLen
                            urgentLen = 0
                            val swap = urgent
                            urgent = sending
                            sending = swap
                        } else {
                            total = staged
                            staged = 0
                            val swap = staging
                            staging = sending
                            sending = swap
                        }
                        flushNow = false
                        fromIdle = false
                        lock.notifyAll()
                    }
                    if (total <= maxBatch) {
                        if (!ended) peer.writeChunk(sending, 0, total, batch = true)
                    } else {
                        var pos = 0
                        while (pos < total && !ended) {
                            var end = pos
                            while (end < total) {
                                val pktLen = Frames.frameSize(sending, end, total)
                                if (end > pos && end + pktLen - pos > maxBatch) break
                                end += pktLen
                            }
                            peer.writeChunk(sending, pos, end - pos, batch = true)
                            pos = end
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                close()
                fail(Fault.PEER_WRITE, e)
            }
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                lock.notifyAll()
            }
        }
    }

    private fun PeerStream.read(packet: ByteArray): Int {
        val size = wire?.read(packet) ?: Frames.read(input, packet)
        if (size < 0) fail(Fault.REMOTE_STOP)
        else {
            lastData = nowMs()
            received += size
        }
        return size
    }

    // Each direction has its own state so failures on simultaneous reads and
    // writes are attributed to the operation that actually failed.
    private class Io(var step: Fault)

    @Synchronized private fun runIo(initial: Fault, block: Io.() -> Unit) {
        if (ended) return
        workers.execute {
            val io = Io(initial)
            try {
                io.block()
            } catch (e: Exception) {
                fail(io.step, e)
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
            serve(tcp(client), RELAY_PORT)
        }
    }

    internal fun connect(endpoint: InetSocketAddress, bind: (Socket) -> Unit) = runIo(Fault.NETWORK_BIND) {
        // Both network callbacks can arrive before A has opened its socket.
        for (retry in 1..15) {
            step = Fault.NETWORK_BIND
            val socket = track(Socket())
            // Android creates a Socket's native descriptor lazily. Network.bindSocket
            // initializes it; VpnService.protect(Socket) only reads the existing fd.
            bind(socket)
            step = Fault.VPN_PROTECT
            if (!protect(socket)) {
                socket.close()
                fail(step)
                return@runIo
            }
            step = Fault.TCP_CONNECT
            tcpAttempts = retry
            try {
                socket.connect(endpoint, 1500)
            } catch (e: IOException) {
                socket.close()
                if (ended || retry == 15) throw e
                Thread.sleep(300)
                continue
            }
            receive(tcp(socket))
            return@runIo
        }
    }

    internal fun bridge(client: Socket, relayPort: Int = RELAY_PORT) = runIo(Fault.PEER_CHECK) {
        serve(tcp(track(client)), relayPort)
    }

    // Own the socket before scheduling work so even an immediate stop closes it.
    @Synchronized fun bluetooth(
        peer: PeerStream, host: Boolean, transport: Transport, code: String, fixed: Boolean,
        relayPort: Int = RELAY_PORT
    ) {
        check(enhanced && transport.isBluetooth)
        track(peer.socket)
        batchCoded = transport == Transport.CODED
        batchLimit = if (batchCoded) CODED_BATCH else CLASSIC_BATCH
        runIo(Fault.BT_AUTH) {
            val encrypted = BluetoothProtocol.authenticate(peer, host, transport, code, fixed)
            if (host) serve(encrypted, relayPort) else receive(encrypted)
        }
    }

    private fun Io.serve(peer: PeerStream, relayPort: Int) {
        if (enhanced) {
            step = Fault.SEND_ID
            val mask = WireMethods.mask(offers)
            val hello = ByteBuffer.allocate(if (mask == 0) 12 else 13)
                .putInt(if (mask == 0) WINDOW_HELLO else WINDOW_OFFERS)
                .putLong(requireNotNull(window))
            if (mask != 0) hello.put(mask.toByte())
            peer.output.write(hello.array())
            peer.output.flush()
            step = Fault.PEER_READ
            peer.readTimeout(8000)
            if (peer.input.readUnsignedByte() != WINDOW_ACK) throw IOException("Window not accepted")
            peer.readTimeout(0)
        }
        // Competing transports must authenticate and finish the window handshake
        // before claiming the sole relay connection. A losing candidate exits quietly.
        if (ended) return
        step = Fault.PEER_CHECK
        if (!admit()) {
            close()
            return
        }
        step = Fault.RELAY_CONNECT
        val relay = track(Socket())
        relay.connect(InetSocketAddress("127.0.0.1", relayPort), 3000)
        relay.tcpNoDelay = true
        step = Fault.RELAY_ID
        relay.soTimeout = 5000
        val incoming = DataInputStream(relay.getInputStream().buffered(32 * 1024))
        val id = incoming.readInt()
        relay.soTimeout = 0
        step = Fault.SEND_ID
        peer.output.write(ByteBuffer.allocate(4).putInt(id).array())
        peer.output.flush()
        startWire(peer, true, offers)
        activate()
        runIo(Fault.RELAY_READ) {
            val buf = ByteArray(65535)
            while (!ended) {
                step = Fault.RELAY_READ
                val n = Frames.read(incoming, buf)
                step = Fault.PEER_WRITE
                peer.write(buf, n)
            }
        }
        step = Fault.PEER_READ
        val out = relay.getOutputStream()
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            if (Frames.allowed(buf, n)) {
                step = Fault.RELAY_WRITE
                out.write(buf, 0, n)
            } else filtered++
        }
    }

    private fun Io.receive(peer: PeerStream) {
        step = Fault.RECEIVE_ID
        peer.readTimeout(8000)
        var methods = emptySet<Transport>()
        val id = if (enhanced) {
            val header = peer.input.readInt()
            if (header != WINDOW_HELLO && header != WINDOW_OFFERS) throw IOException("Invalid window header")
            val offered = peer.input.readLong()
            if (header == WINDOW_OFFERS) methods = WireMethods.decode(peer.input.readUnsignedByte())
            if (window != null && window != offered) {
                // No ACK: A cannot start its relay or mark the link active.
                peer.socket.close()
                fail(Fault.WINDOW_CHANGED)
                return
            }
            peer.output.writeByte(WINDOW_ACK)
            offered
        } else null
        // Unmodified gnirehtet client ID.
        peer.input.readInt()
        peer.readTimeout(0)
        startWire(peer, false, methods)
        if (methods.isNotEmpty() && !ended) onOffers(methods.toSet())
        step = Fault.VPN_START
        attempt.attach({ establish()?.let(::AndroidTun) }) { packet, size ->
            if (ended) return@attach
            if (Frames.allowed(packet, size)) {
                try {
                    dnsMonitor?.observe(packet, size, reply = false)
                    peer.write(packet, size)
                } catch (e: Exception) {
                    fail(Fault.PEER_WRITE, e)
                }
            } else filtered++
        }
        activate(id)
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            step = Fault.VPN_WRITE
            if (attempt.write(buf, n)) {
                dnsMonitor?.observe(buf, n, reply = true)
            } else {
                dropped++
                val now = nowMs()
                if (now >= nextDropNotice) {
                    nextDropNotice = now + 5_000
                    checkQuality()
                }
            }
        }
    }
}
