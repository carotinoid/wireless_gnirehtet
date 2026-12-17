package io.github.gys0821.wgni

import android.content.Context
import android.net.Network
import android.os.Handler
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

// An optional peer check on its own PSK-protected Wi-Fi Aware path. Bluetooth
// retains the VPN and relay. This object owns only its discovery and socket.
internal class BluetoothCompanion(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val code: String,
    private val protect: (Socket) -> Boolean,
    private val ready: (Network) -> Unit,
    private val lost: () -> Unit
) : ControlLink {
    private companion object {
        const val PORT = 31419
        const val PERIOD_MS = 20_000L
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicReference<Closeable?>()
    private var aware: AwareLink? = null
    private var network: Network? = null
    private var delivered = false
    @Volatile private var closed = false
    private val timeout = Runnable { failed() }
    private val pulse = Runnable { runIo { checkPeer() } }
    private lateinit var channel: Heartbeat

    override fun start() {
        if (closed || aware != null) return
        main.postDelayed(timeout, 25_000)
        try {
            require(code.length == 43)
            val link = AwareLink(context, main, host, code, fixed = true,
                frequencies = {}, progress = {}, waitingReply = {}, rediscover = { failed() },
                ready = ::open, fail = { failed() }, disconnected = { failed() }, port = PORT)
            aware = link
            link.start()
        } catch (_: RuntimeException) {
            failed()
        }
    }

    private fun open(path: Network, local: Inet6Address, peer: Inet6Address) {
        if (closed || network != null) return
        network = path
        runIo {
            val socket = if (host) accept(local, peer) else connect(path, peer)
            socket.soTimeout = 8_000
            socket.tcpNoDelay = true
            channel = Heartbeat(socket, host, code)
            checkPeer()
        }
    }

    private fun runIo(action: () -> Unit) {
        if (closed) return
        worker.execute {
            try {
                action()
            } catch (_: Exception) {
                main.post { failed() }
            }
        }
    }

    private fun <T : Closeable> track(resource: T): T {
        pending.set(resource)
        if (closed) {
            pending.getAndSet(null)?.close()
            throw IOException("Closed")
        }
        return resource
    }

    private fun accept(local: Inet6Address, peer: Inet6Address): Socket {
        // AwareLink supplies scoped link-local addresses for this exact path.
        track(ServerSocket()).use { listener ->
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(local, PORT), 1)
            listener.soTimeout = 15_000
            val client = track(listener.accept())
            val remote = client.inetAddress as? Inet6Address ?: throw IOException("Unexpected address")
            if (remote != peer || (remote.scopeId != 0 && remote.scopeId != peer.scopeId))
                throw IOException("Unexpected peer")
            return client
        }
    }

    private fun connect(path: Network, peer: Inet6Address): Socket {
        // B can receive its network callback before A begins listening.
        val address = InetSocketAddress(peer, PORT)
        for (attempt in 1..15) {
            val socket = track(Socket())
            path.bindSocket(socket)
            if (closed || !protect(socket)) throw IOException("VPN protection unavailable")
            try {
                socket.connect(address, 1_200)
                return socket
            } catch (e: IOException) {
                socket.close()
                if (closed || attempt == 15) throw e
                Thread.sleep(350)
            }
        }
        throw IOException("No listener")
    }

    private fun checkPeer() {
        // Only B runs a periodic timer. A blocks on its worker until a
        // challenge arrives, so the two phones' clocks need not stay in sync.
        do {
            channel.exchange()
            main.post {
                if (closed) return@post
                main.removeCallbacks(timeout)
                main.postDelayed(timeout, if (host) 65_000L else PERIOD_MS + 15_000)
                if (!host) main.postDelayed(pulse, PERIOD_MS)
                if (!delivered) {
                    delivered = true
                    ready(requireNotNull(network))
                }
            }
        } while (host && !closed)
    }

    private fun failed() {
        if (closed) return
        close()
        lost()
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(pulse)
        worker.shutdownNow()
        // Interrupt alone cannot cancel a blocking accept, connect or read.
        pending.getAndSet(null)?.let { value ->
            thread(name = "WGNI Aware close") { runCatching { value.close() } }
        }
        aware?.close()
        aware = null
    }

    // Both roles prove knowledge of the per-connection secret before either
    // reports ready. Fresh challenges and distinct roles reject replay and echo.
    private class Heartbeat(private val socket: Socket, private val host: Boolean, code: String) {
        private val input = DataInputStream(socket.getInputStream())
        private val output = socket.getOutputStream()
        private val random = SecureRandom()
        private val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(code.toByteArray(), algorithm))
        }

        fun exchange() {
            val local = ByteArray(16).also(random::nextBytes)
            if (!host) output.write(local)
            val remote = ByteArray(16).also(input::readFully)
            if (host) output.write(local)
            val challenge = if (host) local + remote else remote + local
            fun proof(provider: Boolean) = mac.doFinal(
                "WGNI/aware-check/1/${if (provider) "A" else "B"}".toByteArray() + challenge)
            if (!host) output.write(proof(false))
            val received = ByteArray(mac.macLength).also(input::readFully)
            if (!MessageDigest.isEqual(received, proof(!host))) throw IOException("Invalid peer proof")
            if (host) {
                output.write(proof(true))
                socket.soTimeout = 55_000
            }
        }
    }
}
