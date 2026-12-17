package io.github.gys0821.wgni

import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.net.DatagramSocket
import java.util.concurrent.Executors

internal interface ControlLink : Closeable {
    fun start()
}

// B only. A local testtun can be marked connected before it can carry a
// packet. Require a round trip on the exact network before reporting it and
// keep checking independently of the encrypted Bluetooth stream.
internal class VirtualControl(
    private val context: Context,
    private val main: Handler,
    private val protect: (DatagramSocket) -> Boolean,
    private val ready: (Network) -> Unit,
    private val failed: (VirtualIssue) -> Unit
) : ControlLink {
    private val worker = Executors.newSingleThreadExecutor()
    private var client: ShizukuClient? = null
    private var probe: VirtualProbe? = null
    private var path: Network? = null
    private var delivered = false
    private var closed = false
    private val timeout = Runnable { fail(VirtualIssue.TIMEOUT) }
    private val pulse = Runnable { checkPath() }

    override fun start() {
        if (closed || client != null) return
        main.postDelayed(timeout, 15_000)
        try {
            val connection = ShizukuClient(context, ::connected) { status ->
                fail(when (status) {
                    ShizukuClient.Status.MISSING -> VirtualIssue.MISSING
                    ShizukuClient.Status.DENIED -> VirtualIssue.DENIED
                    ShizukuClient.Status.INCOMPATIBLE -> VirtualIssue.INCOMPATIBLE
                    else -> if (delivered) VirtualIssue.LOST else VirtualIssue.SETUP
                })
            }
            client = connection
            connection.start()
        } catch (_: RuntimeException) {
            fail(VirtualIssue.SETUP)
        } catch (_: LinkageError) {
            fail(VirtualIssue.INCOMPATIBLE)
        }
    }

    private fun connected(network: Network, tun: ParcelFileDescriptor) {
        if (closed || path != null) {
            runCatching { tun.close() }
            return
        }
        path = network
        probe = VirtualProbe(network, tun, protect)
        checkPath()
    }

    private fun checkPath() {
        val current = probe ?: return
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 6_000)
        worker.execute {
            val ok = runCatching { current.check() }.isSuccess
            main.post {
                if (closed) return@post
                if (!ok) return@post fail(VirtualIssue.PROBE)
                main.removeCallbacks(timeout)
                main.postDelayed(pulse, 30_000)
                if (!delivered) {
                    delivered = true
                    ready(requireNotNull(path))
                }
            }
        }
    }

    private fun fail(reason: VirtualIssue) {
        if (closed) return
        close()
        failed(reason)
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(pulse)
        main.removeCallbacks(timeout)
        runCatching { probe?.close() }
        probe = null
        worker.shutdownNow()
        runCatching { client?.close() }
        client = null
        path = null
    }
}
