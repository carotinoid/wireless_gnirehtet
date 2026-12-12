package io.github.gys0821.wgni

import android.app.*
import android.content.Intent
import android.net.*
import android.os.Handler
import android.os.Looper
import java.net.InetAddress

class LinkService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private lateinit var codes: FixedCodes
    private var host = false
    private var fixed = false
    private val accepting get() = host && fixed
    private var secret: String? = null
    private var running = false
    private var monitoring = false
    private var link: AwareLink? = null
    private var transfer: Transfer? = null
    private var dnsServers: List<InetAddress> = emptyList()
    private var generation = 0L
    private var active = false
    private var retryDelay = 1000L
    private var lastIssue: String? = null
    private val retry = Runnable { if (running && accepting) startAttempt() }
    private val timeout = Runnable { endAttempt(if (fixed) R.string.fixed_timeout else R.string.timeout) }

    override fun onCreate() {
        super.onCreate()
        codes = FixedCodes(this)
    }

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
            main.post { if (running && monitoring && !mobile()) finish(R.string.mobile) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (running) finish(R.string.idle) else stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        host = intent?.getBooleanExtra("host", false) == true
        fixed = intent?.getBooleanExtra("fixed", false) == true
        running = true
        try {
            startForeground(1, notification())
            secret = if (fixed) {
                try {
                    codes.read(host)
                } catch (_: Exception) {
                    finish(R.string.storage_error)
                    return START_NOT_STICKY
                }
            } else PairCode.parse(intent?.getStringExtra("code").orEmpty())
            if (secret == null) {
                finish(R.string.invalid_key)
                return START_NOT_STICKY
            }
            awareError()?.let { finish(it); return START_NOT_STICKY }
            if (host) {
                if (!mobile()) {
                    finish(R.string.mobile)
                    return START_NOT_STICKY
                }
                cm.registerDefaultNetworkCallback(monitor, main)
                monitoring = true
            } else {
                // Freeze the selection across discovery retries for this B session.
                val addresses = DnsSettings.load(getSharedPreferences("choices", MODE_PRIVATE)).servers()
                if (addresses == null) {
                    finish(Fault.DNS_CONFIG.message, Fault.DNS_CONFIG.diagnostic(false))
                    return START_NOT_STICKY
                }
                dnsServers = addresses.map { InetAddresses.parseNumericAddress(it) }
                if (prepare(this) != null) {
                    finish(R.string.vpn_permission)
                    return START_NOT_STICKY
                }
            }
            retryDelay = 1000L
            lastIssue = null
            if (!accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
            startAttempt()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            finish(R.string.failed)
        }
        return START_NOT_STICKY
    }

    internal fun vpnBuilder(network: Network, servers: List<InetAddress>): Builder {
        require(servers.isNotEmpty())
        val builder = Builder().setSession(getString(R.string.app_name))
            .addAddress(InetAddresses.parseNumericAddress("10.0.0.2"), 32)
            .addRoute(InetAddresses.parseNumericAddress("0.0.0.0"), 0)
            .setMtu(1500).setUnderlyingNetworks(arrayOf(network)).setBlocking(false)
        servers.forEach { builder.addDnsServer(it) }
        return builder
    }

    // A fixed provider keeps the foreground service and mobile monitor alive.
    // Each peer gets a fresh discovery session, data path and pair of sockets.
    private fun startAttempt() {
        val code = secret ?: return
        val attempt = generation
        try {
            awareError()?.let { finish(it); return }
            if (host && !mobile()) {
                finish(R.string.mobile)
                return
            }
            Link.show(if (accepting) R.string.fixed_waiting else R.string.waiting, host,
                if (host && !fixed) code else null, diagnostic = lastIssue, fixed = fixed)
            val next = AwareLink(this, main, host, code, fixed,
                progress = {
                    // No idle time limit for A. Bound the setup once B is selected.
                    if (accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
                    Link.show(R.string.connecting, host, fixed = fixed)
                },
                rediscover = {
                    // No data path or transfer exists yet. Keep B's original setup deadline.
                    if (fixed && !host && running && generation == attempt) {
                        generation++
                        link?.close()
                        link = null
                        startAttempt()
                    }
                },
                ready = { network, local, peer ->
                    val servers = dnsServers
                    val task = Transfer(
                        protect = { protect(it) },
                        establish = { vpnBuilder(network, servers).establish() },
                        dnsMonitor = if (host) null else DnsMonitor(servers, main) { delayed ->
                            if (running && generation == attempt && active) {
                                Link.show(if (delayed) R.string.dns_delay else R.string.active, false, fixed = fixed)
                            }
                        },
                        active = { main.post {
                            if (running && generation == attempt) {
                                main.removeCallbacks(timeout)
                                active = true
                                retryDelay = 1000L
                                Link.show(R.string.active, host, fixed = fixed)
                            }
                        } },
                        failure = { fault, error -> main.post {
                            // Both IO workers may fail when one peer disconnects.
                            if (running && generation == attempt) disconnected(fault, error)
                        } }
                    )
                    transfer = task
                    task.start(host, network, local, peer)
                },
                fail = { endAttempt(it) },
                disconnected = { disconnected(it) }
            )
            link = next
            next.start()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            finish(R.string.failed)
        }
    }

    private fun disconnected(fault: Fault, error: Exception? = null) {
        val left = active && (fault == Fault.PEER_READ || fault == Fault.PEER_WRITE || fault == Fault.DATA_LOST)
        endAttempt(fault.message, fault.diagnostic(host, error), left)
    }

    private fun endAttempt(message: Int, diagnostic: String? = null, left: Boolean = false) {
        if (!running) return
        if (!accepting || message == R.string.permission || message == R.string.unsupported) {
            finish(message, diagnostic)
            return
        }
        closeAttempt()
        lastIssue = if (left) null else listOfNotNull(getString(message), diagnostic).joinToString("\n")
        Link.show(R.string.fixed_restarting, true, diagnostic = lastIssue, fixed = true)
        main.postDelayed(retry, retryDelay)
        retryDelay = (retryDelay * 2).coerceAtMost(30000L)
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
            .setContentText(getString(if (accepting) R.string.fixed_notification else R.string.notification))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null,
                getString(if (accepting) R.string.stop_allowing else R.string.stop), close).build())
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

    private fun closeAttempt() {
        generation++
        active = false
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        transfer?.close()
        transfer = null
        link?.close()
        link = null
    }

    private fun release(message: Int, diagnostic: String? = null) {
        running = false
        closeAttempt()
        secret = null
        dnsServers = emptyList()
        lastIssue = null
        if (monitoring) cm.unregisterNetworkCallback(monitor)
        monitoring = false
        Link.show(message, diagnostic = diagnostic)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (running) release(R.string.idle)
        super.onDestroy()
    }

    companion object {
        internal const val STOP = "io.github.gys0821.wgni.STOP"
        private const val SETUP_TIMEOUT = 120000L
    }
}
