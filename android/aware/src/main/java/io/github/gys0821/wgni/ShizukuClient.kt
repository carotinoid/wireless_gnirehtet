package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Network
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executors
import rikka.shizuku.Shizuku

// Main-thread ownership. Binder work and waiting for the Network run off
// the Bluetooth packet pumps. The recipient of ready owns the descriptor.
internal class ShizukuClient(
    context: Context,
    private val ready: (Network, ParcelFileDescriptor) -> Unit,
    private val failed: (Status) -> Unit
) : Closeable {
    enum class Status { MISSING, INCOMPATIBLE, DENIED, READY, FAILED }

    companion object {
        fun status(): Status = try {
            when {
                !Shizuku.pingBinder() -> Status.MISSING
                Shizuku.isPreV11() || Shizuku.getVersion() < 13 -> Status.INCOMPATIBLE
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Status.DENIED
                else -> Status.READY
            }
        } catch (_: RuntimeException) {
            Status.FAILED
        }

        // Never ask in the background or during a transport change.
        fun requestPermission(requestCode: Int): Boolean = status() == Status.DENIED && runCatching {
            Shizuku.requestPermission(requestCode)
        }.isSuccess

        fun observe(changed: () -> Unit): Closeable {
            val main = Handler(Looper.getMainLooper())
            var listening = true
            val update = Runnable { if (listening) changed() }
            val received = Shizuku.OnBinderReceivedListener { main.post(update) }
            val died = Shizuku.OnBinderDeadListener { main.post(update) }
            val result = Shizuku.OnRequestPermissionResultListener { _, _ -> main.post(update) }
            Shizuku.addBinderReceivedListener(received)
            Shizuku.addBinderDeadListener(died)
            Shizuku.addRequestPermissionResultListener(result)
            return Closeable {
                listening = false
                Shizuku.removeBinderReceivedListener(received)
                Shizuku.removeBinderDeadListener(died)
                Shizuku.removeRequestPermissionResultListener(result)
                main.removeCallbacks(update)
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val owner = Binder()
    // A late unbind must never remove a replacement connection's service.
    private val args = Shizuku.UserServiceArgs(ComponentName(context, TestLinkService::class.java))
        .processNameSuffix("wgni_test_link").version(BuildConfig.VERSION_CODE)
        .daemon(false).tag(UUID.randomUUID().toString())
    private val request = TestNetworkRequest(context.applicationContext) {
        main.post { fail(Status.FAILED) }
    }
    private val death = Shizuku.OnBinderDeadListener { main.post { fail(Status.MISSING) } }
    private var started = false
    @Volatile private var closed = false
    private var binding = false
    private var opened = false
    private var service: ITestLink? = null
    private val connection = Connection(this)

    // The SDK may retain a callback if the host dies during service startup.
    // Detach it on close so it cannot retain the VPN service or a later session.
    private class Connection(var client: ShizukuClient?) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            val target = client ?: return
            if (target.service != null) return
            val link = ITestLink.Stub.asInterface(binder) ?: return target.fail(Status.FAILED)
            target.service = link
            target.worker.execute { target.open(link) }
        }

        override fun onServiceDisconnected(name: ComponentName) { client?.fail(Status.FAILED) }
    }

    fun start() {
        if (started || closed) return
        started = true
        Shizuku.addBinderDeadListener(death)
        worker.execute {
            val state = status()
            // Keep SDK connection-cache changes serialized with its callbacks.
            main.post {
                if (closed) return@post
                if (state != Status.READY) return@post fail(state)
                binding = true
                try {
                    Shizuku.bindUserService(args, connection)
                } catch (_: RuntimeException) {
                    fail(Status.FAILED)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun open(link: ITestLink) {
        if (closed) return
        try {
            val info = link.open(owner)
            val tun = requireNotNull(info.getParcelable<ParcelFileDescriptor>("tun"))
            var posted = false
            try {
                if (closed) return
                val iface = requireNotNull(info.getString("iface"))
                val network = request.acquire(iface) { !closed && link.activate(owner) }
                posted = main.post {
                    if (closed) runCatching { tun.close() } else {
                        opened = true
                        ready(network, tun)
                    }
                }
            } finally {
                if (!posted) runCatching { tun.close() }
            }
        } catch (_: Exception) {
            main.post { fail(Status.FAILED) }
        }
    }

    private fun fail(state: Status) {
        if (closed) return
        close()
        failed(state)
    }

    override fun close() {
        if (closed) return
        closed = true
        connection.client = null
        if (started) Shizuku.removeBinderDeadListener(death)
        runCatching { request.close() }
        // Serialize release with any open/activate still in Binder.
        worker.execute {
            runCatching { service?.close(owner) }
            if (binding) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
                // A dead binder can be delivered before linkToDeath succeeds.
                // In that case no death callback will clear the SDK's cache.
                if (!opened) main.post {
                    runCatching { Shizuku.unbindUserService(args, connection, false) }
                }
            }
        }
        worker.shutdown()
    }
}
