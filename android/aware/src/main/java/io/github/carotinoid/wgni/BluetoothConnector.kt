package io.github.carotinoid.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Handler
import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// One pending accept/connect per attempt. Closing the pending socket aborts
// blocking Android Bluetooth calls, including an in-flight service lookup.
// Transfer owns the socket from the ready callback onward.
internal class BluetoothConnector(
    private val main: Handler,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private var pending: Closeable? = null
    @Volatile private var closed = false

    fun listen(open: () -> BluetoothServerSocket, listening: ((Int) -> Unit)? = null) =
        accept(open) { server ->
            if (listening != null) {
                val psm = server.psm
                deliver { listening(psm) }
            }
        }

    // Only LE CoC exposes a PSM. An RFCOMM listener is ready once Android
    // returns the bound socket and has registered the SDP record.
    fun listenClassic(open: () -> BluetoothServerSocket, listening: () -> Unit) =
        accept(open) { deliver(listening) }

    private fun accept(open: () -> BluetoothServerSocket, bound: (BluetoothServerSocket) -> Unit) {
        run(Fault.BT_LISTEN) {
            track(open()).use { server ->
                bound(server)
                track(server.accept())
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(open: () -> BluetoothSocket) {
        run(Fault.BT_CONNECT) { track(open()).apply { connect() } }
    }

    @Synchronized private fun <T : Closeable> track(socket: T): T {
        if (closed) {
            socket.close()
            throw IOException("Cancelled")
        }
        pending = socket
        return socket
    }

    private fun deliver(action: () -> Unit) {
        if (!main.post { if (!closed) action() }) close()
    }

    private fun run(fault: Fault, open: () -> BluetoothSocket) {
        thread(name = "WGNI Bluetooth") {
            try {
                val socket = open()
                deliver {
                    val handoff = synchronized(this) {
                        if (closed) false else {
                            pending = null
                            true
                        }
                    }
                    if (handoff) ready(socket) else runCatching { socket.close() }
                }
            } catch (e: Exception) {
                deliver {
                    close()
                    fail(if (e is SecurityException) Fault.BT_PERMISSION else fault, e)
                }
            }
        }
    }

    override fun close() {
        val socket = synchronized(this) {
            closed = true
            pending.also { pending = null }
        }
        runCatching { socket?.close() }
    }
}
