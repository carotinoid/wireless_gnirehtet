package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS

// Only used after both peers have negotiated controls on the encrypted Aware link.
// At a frame boundary, a valid IPv4 header starts with 0x45..0x4f. Other byte
// values in a packet (including the three controls below) are always opaque.
internal class PeerWire(
    private val socket: Socket,
    private val onTimeout: () -> Unit,
    private val onError: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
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
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = socket.getOutputStream()
    private val writeLock = Any()
    private val writer = Executors.newSingleThreadExecutor()
    private val pending = mutableSetOf<Int>()
    @Volatile private var state = State.OPEN
    private var started = false
    private var lastReceived = clock()
    private var deadline = lastReceived + IDLE_MS
    @Volatile private var probes = 0

    @Synchronized fun start() {
        if (started || state != State.OPEN) return
        started = true
        scheduleCheck(IDLE_MS)
    }

    @Synchronized fun lastResponseMs(): Long = (clock() - lastReceived).coerceAtLeast(0)

    // The sole reader consumes every control locally. Only an explicit STOP
    // returns -1. A TCP EOF, including mid-frame, remains a transport failure.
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

    fun write(buf: ByteArray, n: Int) {
        validate(buf, n)
        synchronized(writeLock) {
            if (state == State.OPEN) output.write(buf, 0, n)
        }
    }

    @Synchronized private fun received(first: Int) {
        if (state != State.OPEN) return
        lastReceived = clock()
        deadline = lastReceived + IDLE_MS
        probes = 0
        if (first == PING) enqueue(PONG)
    }

    // Keep just one timer, even under sustained traffic. Every probe gets a
    // fresh response interval if the scheduler ran late during device sleep.
    private fun scheduleCheck(delay: Long) {
        timer.schedule(Runnable(::checkPeer), delay, MILLISECONDS)
    }

    private fun checkPeer() {
        synchronized(this) {
            if (state != State.OPEN) return
            val now = clock()
            if (now < deadline) {
                scheduleCheck(deadline - now)
                return
            }
            if (probes < MAX_MISSES) {
                probes++
                deadline = now + RESPONSE_MS
                scheduleCheck(RESPONSE_MS)
                enqueue(PING)
                return
            }
            state = State.CLOSED
        }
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
                    if (state == State.OPEN && (signal != PING || probes != 0)) output.write(signal)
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
        runCatching { socket.close() }
        writer.shutdownNow()
        timer.shutdownNow()
    }
}
