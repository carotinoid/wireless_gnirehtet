package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Handler
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

// One pending accept/connect per attempt. Closing the pending socket aborts
// blocking Android Bluetooth calls, including a connect waiting for pairing.
// Transfer owns the socket from the ready callback onward.
internal class BluetoothConnector(
    private val main: Handler,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private var pending: Closeable? = null
    private var closed = false

    @SuppressLint("MissingPermission")
    fun classic(adapter: BluetoothAdapter, host: Boolean, address: String?, serviceId: UUID) {
        if (host) {
            listen({ adapter.listenUsingRfcommWithServiceRecord("WGNI", serviceId) })
        } else {
            // Never try other bonded devices if the selected provider disappears.
            val provider = try {
                adapter.bondedDevices.firstOrNull { it.address == address }
            } catch (e: SecurityException) {
                fail(Fault.BT_PERMISSION, e)
                return
            }
            if (provider == null) fail(Fault.BT_PAIR, null)
            else connect { provider.createRfcommSocketToServiceRecord(serviceId) }
        }
    }

    fun listen(open: () -> BluetoothServerSocket, listening: ((Int) -> Unit)? = null) {
        run(Fault.BT_LISTEN) {
            track(open()).use { server ->
                if (listening != null) {
                    val psm = server.psm
                    deliver { listening(psm) }
                }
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
                    pending = null
                    ready(socket)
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
