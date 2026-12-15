package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS

// RFCOMM and LE CoC provide streams but no IP socket or Android Network.
// The service bounds Bluetooth setup by closing the socket on timeout.
internal class PeerStream(val socket: Closeable, input: InputStream, output: OutputStream) {
    constructor(socket: Socket) : this(socket, socket.getInputStream(), socket.getOutputStream())
    val input = DataInputStream(input)
    val output = DataOutputStream(output)

    fun readTimeout(ms: Int) {
        (socket as? Socket)?.soTimeout = ms
    }
}

// Only used after both peers have negotiated controls on an encrypted link.
// At a frame boundary, a valid IPv4 header starts with 0x45..0x4f. Other byte
// values in a packet (including the three controls below) are always opaque.
internal class PeerWire(
    private val peer: PeerStream,
    private val onTimeout: () -> Unit,
    private val onError: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val onLate: () -> Unit = {}
) : Closeable {
    private companion object {
        const val PING = 1
        const val PONG = 2
        const val STOP = 3
        const val IDLE_MS = 20_000L
        const val RESPONSE_MS = 10_000L
        const val MAX_MISSES = 3
        const val STOP_MS = 300L
    }

    private enum class State { OPEN, STOPPING, REMOTE_STOP, CLOSED }
    private val input = DataInputStream(peer.input.buffered())
    private val output = peer.output
    private val writeLock = Any()
    private val writer = Executors.newSingleThreadExecutor()
    private val pending = mutableSetOf<Int>()
    @Volatile private var state = State.OPEN
    private var started = false
    private var lastReceived = clock()
    private var deadline = lastReceived + IDLE_MS
    @Volatile private var probes = 0
    @Volatile var pings = 0
        private set
    @Volatile var pongs = 0
        private set

    @Synchronized fun start() {
        if (started || state != State.OPEN) return
        started = true
        scheduleCheck(IDLE_MS)
    }

    @Synchronized fun lastResponseMs(): Long = (clock() - lastReceived).coerceAtLeast(0)

    // The sole reader consumes every control locally. Only an explicit STOP
    // returns -1. An EOF, including mid-frame, remains a transport failure.
    fun read(buf: ByteArray): Int {
        while (true) {
            input.mark(1)
            when (val first = input.readUnsignedByte()) {
                PING, PONG -> received(first)
                STOP -> {
                    synchronized(this) { if (state == State.OPEN) state = State.REMOTE_STOP }
                    return -1
                }
                in 0x45..0x4f -> {
                    input.reset()
                    val n = Frames.read(input, buf)
                    validate(buf, n)
                    received(first)
                    return n
                }
                else -> throw IOException("Invalid peer frame")
            }
        }
    }

    private fun validate(buf: ByteArray, n: Int) {
        if (n !in 20..buf.size || buf[0].toInt() !in 0x45..0x4f ||
            (buf[0].toInt() and 15) * 4 > n ||
            (buf[2].toInt() and 255) * 256 + (buf[3].toInt() and 255) != n) {
            throw IOException("Invalid IPv4 frame")
        }
    }

    fun write(buf: ByteArray, n: Int): Boolean {
        validate(buf, n)
        synchronized(writeLock) {
            if (state != State.OPEN) return false
            output.write(buf, 0, n)
            return true
        }
    }

    @Synchronized private fun received(first: Int) {
        if (state != State.OPEN) return
        lastReceived = clock()
        deadline = lastReceived + IDLE_MS
        probes = 0
        if (first == PING) enqueue(PONG)
        if (first == PONG) pongs++
    }

    // Keep just one timer, even under sustained traffic. Every probe gets a
    // fresh response interval if the scheduler ran late during device sleep.
    private fun scheduleCheck(delay: Long) {
        timer.schedule(Runnable(::checkPeer), delay, MILLISECONDS)
    }

    private fun checkPeer() {
        val expired: Boolean
        synchronized(this) {
            if (state != State.OPEN) return
            val now = clock()
            if (now < deadline) {
                scheduleCheck(deadline - now)
                return
            }
            expired = probes >= MAX_MISSES
            if (expired) {
                state = State.CLOSED
            } else {
                probes++
                deadline = now + RESPONSE_MS
                scheduleCheck(RESPONSE_MS)
                enqueue(PING)
                // Signal the first missed response interval once per quiet spell.
                if (probes != 2) return
            }
        }
        if (!expired) return onLate()
        try { onTimeout() } finally { shutdown() }
    }

    // Called with the state lock held. No socket write can hold that lock or
    // the timer thread. Coalesce controls if the socket is backpressured.
    private fun enqueue(signal: Int) {
        if (!pending.add(signal)) return
        writer.execute {
            synchronized(this) { pending.remove(signal) }
            try {
                synchronized(writeLock) {
                    if (state == State.OPEN && (signal != PING || probes != 0)) {
                        output.write(signal)
                        // A queued check may be coalesced or stuck behind a data write.
                        if (signal == PING) pings++
                    }
                }
            } catch (e: Exception) {
                if (state == State.OPEN) onError(e)
            }
        }
    }

    // Keep the socket open for the full grace period after a successful STOP.
    // Closing immediately with uploads still in flight can cause a TCP reset
    // before the peer reads the control. A stuck writer cannot delay the timer.
    @Synchronized fun requestStop() {
        if (state != State.OPEN) return
        state = State.STOPPING
        timer.schedule(Runnable(::finishStop), STOP_MS, MILLISECONDS)
        writer.execute {
            try {
                synchronized(writeLock) { if (state == State.STOPPING) output.write(STOP) }
            } catch (_: IOException) {
                // The peer may already have left.
                finishStop()
            }
        }
    }

    private fun finishStop() {
        synchronized(this) {
            if (state != State.STOPPING) return
            state = State.CLOSED
        }
        shutdown()
    }

    @Synchronized override fun close() {
        if (state == State.CLOSED || state == State.STOPPING) return
        state = State.CLOSED
        timer.execute { shutdown() }
    }

    private fun shutdown() {
        runCatching { peer.socket.close() }
        writer.shutdownNow()
        timer.shutdownNow()
    }
}
