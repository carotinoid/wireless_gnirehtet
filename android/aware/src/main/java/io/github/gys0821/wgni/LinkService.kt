package io.github.gys0821.wgni

import android.app.*
import android.content.Intent
import android.net.*
import android.os.Handler
import android.os.Looper

class LinkService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private var link: AwareLink? = null
    private var transfer: Transfer? = null
    private var running = false
    private var monitoring = false
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val timeout = Runnable { finish(R.string.timeout) }

    private fun mobile(): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private val monitor = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = checkRoute()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkRoute()
        private fun checkRoute() {
            main.post { if (running && !mobile()) finish(R.string.mobile) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            finish(R.string.idle)
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        val secret = PairCode.parse(intent?.getStringExtra("code").orEmpty())
        if (secret == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val host = intent?.getBooleanExtra("host", false) == true
        running = true
        try {
            startForeground(1, notification())
            awareError()?.let { finish(it); return START_NOT_STICKY }
            if (host) {
                if (!mobile()) {
                    finish(R.string.mobile)
                    return START_NOT_STICKY
                }
                cm.registerDefaultNetworkCallback(monitor, main)
                monitoring = true
            } else if (prepare(this) != null) {
                finish(R.string.vpn_permission)
                return START_NOT_STICKY
            }
            Link.show(R.string.waiting, host, if (host) secret else null)
            main.postDelayed(timeout, 120000)
            link = AwareLink(this, main, host, secret,
                progress = { Link.show(R.string.connecting, host) },
                ready = { network, local, peer ->
                    val task = Transfer(
                        protect = { protect(it) },
                        establish = {
                            Builder().setSession(getString(R.string.app_name))
                                .addAddress("10.0.0.2", 32).addRoute("0.0.0.0", 0)
                                .addDnsServer("8.8.8.8").setMtu(1500)
                                .setUnderlyingNetworks(arrayOf(network)).setBlocking(false).establish()
                        },
                        active = { main.post {
                            if (running) {
                                main.removeCallbacks(timeout)
                                Link.show(R.string.active, host)
                            }
                        } },
                        failure = { fault, error -> main.post {
                            finish(fault.message, fault.diagnostic(host, error))
                        } }
                    )
                    transfer = task
                    task.start(host, network, local, peer)
                },
                fail = { finish(it) },
                disconnected = { finish(it.message, it.diagnostic(host)) }
            )
            link!!.start()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            finish(R.string.failed)
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val channel = "aware"
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(channel, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val close = PendingIntent.getService(this, 1,
            Intent(this, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), close).build())
            .setOngoing(true)
            .build()
    }

    override fun onRevoke() {
        main.post { finish(R.string.vpn_permission) }
    }

    private fun finish(message: Int, diagnostic: String? = null) {
        if (!running) return
        release(message, diagnostic)
        stopSelf()
    }

    private fun release(message: Int, diagnostic: String? = null) {
        running = false
        main.removeCallbacks(timeout)
        transfer?.close()
        transfer = null
        link?.close()
        link = null
        if (monitoring) cm.unregisterNetworkCallback(monitor)
        monitoring = false
        Link.show(message, diagnostic = diagnostic)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (running) release(R.string.idle)
        super.onDestroy()
    }

    private companion object { const val STOP = "io.github.gys0821.wgni.STOP" }
}
