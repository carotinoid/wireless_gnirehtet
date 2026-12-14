package io.github.gys0821.wgni

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.InetAddress
import java.security.SecureRandom

class LinkService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private lateinit var codes: FixedCodes
    private var host = false
    private var fixed = false
    private val accepting get() = host && fixed
    // A's allowance id lasts until "stop allowing". B pins it only after a
    // successful enhanced handshake AND VPN start. Never persist or advertise it.
    // A 点击“停止允许连接”时，连接许可 ID 失效。此 ID 不得持久化或广播。
    // B 只有在增强握手成功且 VPN 启动后才锁定该 ID。
    private var window: Long? = null
    private val resumable get() = !host && fixed && window != null
    private var secret: String? = null
    private var running = false
    private var stopping = false
    private var monitoring = false
    private var watchingAware = false
    private var link: AwareLink? = null
    private var transfer: Transfer? = null
    private var tunnel: TunnelSession? = null
    private var dnsServers: List<InetAddress> = emptyList()
    private var generation = 0L
    private var active = false
    private var retries = 0
    private var recoveries = 0
    private var waitingFor = 0
    private var lastIssue: String? = null
    private var recoveryReason: String? = null
    private val retry = Runnable { if (running && !stopping && link == null) startAttempt() }
    private var timer: ShareTimer? = null
    private var stopMessage = R.string.idle
    private val stop = Runnable { finish(stopMessage) }
    private val timeout = Runnable { endAttempt(if (fixed) R.string.fixed_timeout else R.string.timeout) }
    private fun current(attempt: Long) = running && !stopping && generation == attempt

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
            main.post {
                if (!running || stopping || !monitoring) return@post
                if (mobile()) {
                    if (waitingFor == R.string.mobile_wait) startAttempt()
                } else if (accepting) {
                    pauseUntil(R.string.mobile_wait)
                } else finish(R.string.mobile)
            }
        }
    }

    private val availability = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running || stopping || !watchingAware) return
            if (awareError() == R.string.unavailable) {
                if (accepting || resumable) pauseUntil(R.string.unavailable)
                else finish(R.string.unavailable)
            } else if (waitingFor == R.string.unavailable) startAttempt()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || intent?.action == ShareTimer.EXPIRE) {
            if (!running) stopSelf()
            else if (intent.action == STOP) requestStop(R.string.idle)
            else if (timer?.matches(intent) == true) requestStop(R.string.timer_expired)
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
                if (accepting && intent?.hasExtra(ShareTimer.MINUTES) == true) {
                    startManagedRelay(intent)
                    return START_NOT_STICKY
                }
            } else {
                // Freeze the selection across discovery retries for this B session.
                // B 在本次会话中重试发现时沿用同一组 DNS 设置。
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
                lateinit var session: TunnelSession
                session = TunnelSession { fault, error ->
                    main.post {
                        if (running && !host && tunnel === session) finish(fault.message, fault.diagnostic(false, error))
                    }
                }
                tunnel = session
            }
            beginSession()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            finish(R.string.failed)
        }
        return START_NOT_STICKY
    }

    private fun startManagedRelay(intent: Intent) {
        val minutes = intent.getIntExtra(ShareTimer.MINUTES, -1)
        if (minutes !in 0..ShareTimer.MAX_MINUTES || !codes.hasPin()) {
            finish(R.string.timer_invalid)
            return
        }
        val pin = try {
            codes.readPin()
        } catch (_: Exception) {
            finish(R.string.timer_pin_error)
            return
        }
        val session = ShareTimer(this, main, minutes, ::timerChanged, ::requestStop)
        timer = session
        if (!session.schedule()) {
            finish(R.string.timer_alarm_error)
            return
        }
        Link.deadlineMs = session.deadlineMs
        Link.show(R.string.timer_starting, true, fixed = true)
        updateNotification(recovering = false)
        // Advertise and enable changes only after the relay confirms ownership.
        // 中继确认接管本次会话后，才开始发布服务并允许更改计时器。
        session.connect(pin) {
            Link.changeTimer = session::change
            beginSession()
        }
    }

    private fun timerChanged() {
        val session = timer ?: return
        if (!running || stopping) return
        Link.timerPending = session.updating
        Link.deadlineMs = session.deadlineMs
        if (!session.updating) updateNotification(recovering = false)
        Link.listener?.invoke()
    }

    private fun beginSession() {
        try {
            if (host) {
                cm.registerDefaultNetworkCallback(monitor, main)
                monitoring = true
                window = SecureRandom().nextLong()
            }
            if (fixed) {
                val filter = IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(availability, filter, RECEIVER_NOT_EXPORTED)
                else registerReceiver(availability, filter)
                watchingAware = true
            }
            if (!accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
            startAttempt()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            finish(R.string.failed)
        }
    }

    private fun requestStop(message: Int) {
        if (!running || stopping) return
        if (host && active && link?.enhanced == true) {
            // Allow the peer to receive STOP before closing the relay and the Aware link.
            // 先给对端留出接收 STOP 的时间，再关闭中继和 Aware 链路。
            stopping = true
            Link.changeTimer = null
            Link.listener?.invoke()
            stopMessage = message
            transfer?.requestStop()
            main.postDelayed(stop, 300)
        } else finish(message)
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

    private fun startAttempt() {
        if (timer?.expired == true) {
            requestStop(R.string.timer_expired)
            return
        }
        val code = secret ?: return
        main.removeCallbacks(retry)
        if (accepting && waitingFor != 0) lastIssue = null
        waitingFor = 0
        val attempt = generation
        try {
            awareError()?.let {
                if (it == R.string.unavailable && (accepting || resumable)) pauseUntil(it) else finish(it)
                return
            }
            if (host && !mobile()) {
                if (accepting) pauseUntil(R.string.mobile_wait) else finish(R.string.mobile)
                return
            }
            if (resumable) {
                // Each new scan has its own deadline. A silent publisher cannot
                // leave discovery stuck forever, even if Android sends no error.
                // 每次扫描都单独设置超时，避免发布端无响应且 Android 未报错时一直等待。
                main.postDelayed(timeout, SETUP_TIMEOUT)
                Link.show(R.string.recovering, false, diagnostic = getString(
                    R.string.recovery_attempt, retries.coerceAtLeast(1), lastIssue.orEmpty()), fixed = true)
            } else {
                Link.show(if (accepting) R.string.fixed_waiting else R.string.waiting, host,
                    if (host && !fixed) code else null, diagnostic = lastIssue, fixed = fixed)
            }
            val next = AwareLink(this, main, host, code, fixed,
                frequencies = { if (current(attempt)) Link.updateFrequencies(it) },
                progress = {
                    if (current(attempt)) {
                        // The peer setup timeout is independent of A’s sharing timer.
                        // 选定对端后的连接超时与 A 的共享计时器相互独立。
                        if (accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
                        if (!resumable) Link.show(R.string.connecting, host, fixed = fixed)
                    }
                },
                rediscover = {
                    if (current(attempt) && fixed && !host) {
                        if (resumable) disconnected(Fault.DATA_UNAVAILABLE)
                        else {
                            // Before first connection, keep the original deadline.
                            // 首次连接成功前沿用原定的超时时间。
                            generation++
                            link?.close()
                            link = null
                            startAttempt()
                        }
                    }
                },
                ready = { network, local, peer ->
                    if (current(attempt)) {
                        val enhanced = link?.enhanced == true
                        if (resumable && !enhanced) {
                            // Never silently drop the pinned allowance on a retry.
                            // 重试时始终校验已锁定的连接许可 ID。
                            finish(Fault.WINDOW_CHANGED.message, Fault.WINDOW_CHANGED.diagnostic(false))
                        } else {
                            val task = newTransfer(attempt, network, enhanced)
                            transfer = task
                            task.start(host, network, local, peer)
                        }
                    }
                },
                fail = { if (current(attempt)) endAttempt(it) },
                disconnected = { if (current(attempt)) disconnected(it) }
            )
            link = next
            next.start()
        } catch (_: SecurityException) {
            finish(R.string.permission)
        } catch (_: RuntimeException) {
            endAttempt(R.string.failed)
        }
    }

    private fun newTransfer(attempt: Long, network: Network, enhanced: Boolean): Transfer {
        val servers = dnsServers
        var acceptedWindow: Long? = null
        return Transfer(
            protect = { protect(it) },
            establish = { vpnBuilder(network, servers).establish() },
            tunnel = tunnel,
            enhanced = enhanced,
            window = window,
            accepted = { acceptedWindow = it },
            dnsMonitor = if (host) null else DnsMonitor(servers, main) { delayed ->
                if (current(attempt) && active) {
                    Link.show(if (delayed) R.string.dns_delay else R.string.active, false,
                        diagnostic = Link.diagnostic, fixed = fixed)
                }
            },
            active = { main.post {
                if (current(attempt)) connected(network, enhanced, acceptedWindow)
            } },
            failure = { fault, error -> main.post {
                // Both IO workers may fail when one peer disconnects.
                // 一端断开时，两个 I/O 工作线程都可能报错。
                if (current(attempt)) disconnected(fault, error)
            } }
        )
    }

    private fun connected(network: Network, enhanced: Boolean, acceptedWindow: Long?) {
        main.removeCallbacks(timeout)
        if (resumable) {
            // The VPN outlives each Aware network. Don't report recovery if
            // Android rejected the new bearer or revoked the user's VPN grant.
            // VPN 可跨 Aware 网络保留。若 Android 拒绝新网络或撤销 VPN 授权，不得报告恢复成功。
            try {
                if (!setUnderlyingNetworks(arrayOf(network))) {
                    if (prepare(this) != null) finish(R.string.vpn_permission)
                    else disconnected(Fault.VPN_ROUTE)
                    return
                }
            } catch (_: SecurityException) {
                finish(R.string.vpn_permission)
                return
            } catch (e: RuntimeException) {
                disconnected(Fault.VPN_ROUTE, e)
                return
            }
            recoveries++
            updateNotification(recovering = false)
        }
        if (!host && enhanced) window = acceptedWindow
        active = true
        retries = 0
        lastIssue = null
        Link.lastResponse = transfer?.let { it::lastResponseMs }
        Link.show(R.string.active, host, diagnostic = if (enhanced) null else getString(R.string.legacy_peer), fixed = fixed)
        if (resumable) Link.updateRecovery(recoveries, recoveryReason)
    }

    private fun disconnected(fault: Fault, error: Exception? = null) {
        val detail = fault.diagnostic(host, error)
        when (fault) {
            Fault.REMOTE_STOP, Fault.WINDOW_CHANGED, Fault.VPN_PROTECT, Fault.VPN_START,
            Fault.VPN_READ, Fault.VPN_WRITE, Fault.DNS_CONFIG -> if (!host) {
                finish(fault.message, detail)
                return
            }
            else -> Unit
        }
        val left = active && (fault == Fault.PEER_READ || fault == Fault.PEER_WRITE ||
            fault == Fault.DATA_LOST || fault == Fault.REMOTE_STOP)
        val relay = fault == Fault.RELAY_CONNECT || fault == Fault.RELAY_ID ||
            fault == Fault.RELAY_READ || fault == Fault.RELAY_WRITE
        endAttempt(if (relay && accepting) R.string.relay_wait else fault.message, detail, left)
    }

    // Keep the foreground allowance or the receiver VPN alive. A network
    // callback normally wakes us, with a slow fallback for missed broadcasts.
    // 保持提供端的前台连接许可或接收端的 VPN。通常由网络回调唤醒，另以较长间隔重试，以防错过广播。
    private fun pauseUntil(reason: Int) {
        if (waitingFor == reason) return
        if (active && resumable) {
            recoveryReason = Fault.AWARE_SESSION.diagnostic(false)
            retries = 1
        }
        closeAttempt()
        waitingFor = reason
        lastIssue = getString(reason)
        Link.show(if (host) reason else R.string.recovering, host,
            diagnostic = if (host) null else lastIssue, fixed = true)
        main.postDelayed(retry, 30_000L)
    }

    private fun endAttempt(message: Int, diagnostic: String? = null, left: Boolean = false) {
        if (!running || stopping) return
        if ((!accepting && !resumable) || message == R.string.permission || message == R.string.unsupported) {
            finish(message, diagnostic)
            return
        }
        if (active && resumable) recoveryReason = diagnostic ?: getString(message)
        closeAttempt()
        lastIssue = if (left && accepting) null else listOfNotNull(getString(message), diagnostic).joinToString("\n")
        val delay = RETRY_SECONDS[retries.coerceAtMost(RETRY_SECONDS.lastIndex)]
        retries++
        if (accepting) {
            Link.show(R.string.fixed_restarting, true, diagnostic = lastIssue, fixed = true)
        } else {
            Link.show(R.string.recovering, false, diagnostic =
                getString(R.string.retrying, retries, delay, lastIssue.orEmpty()), fixed = true)
        }
        main.postDelayed(retry, delay * 1000L)
    }

    private fun updateNotification(recovering: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        runCatching { getSystemService(NotificationManager::class.java)?.notify(1, notification(recovering)) }
    }

    private fun notification(recovering: Boolean = false): Notification {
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
            .setContentText(getString(when {
                recovering -> R.string.recovery_notification
                timer?.deadlineMs != null -> R.string.timer_notification
                accepting -> R.string.fixed_notification
                else -> R.string.notification
            }))
            .apply {
                timer?.deadlineMs?.let { end ->
                    setWhen(System.currentTimeMillis() + end - SystemClock.elapsedRealtime())
                    setShowWhen(true)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null,
                getString(if (accepting) R.string.stop_allowing else R.string.stop), close).build())
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
    }

    override fun onRevoke() {
        main.post { if (!host) finish(R.string.vpn_permission) }
    }

    private fun finish(message: Int, diagnostic: String? = null) {
        if (!running) return
        release(message, diagnostic)
        stopSelf()
    }

    private fun closeAttempt() {
        generation++
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        transfer?.close()
        transfer = null
        if (running && resumable && active) {
            // Keep the TUN default route, discarding packets while offline.
            // An empty array explicitly reports no current underlying network.
            // 保留 TUN 默认路由，离线时丢弃数据包。传入空数组明确表示当前没有底层网络。
            runCatching { setUnderlyingNetworks(emptyArray()) }
            updateNotification(recovering = true)
        }
        active = false
        link?.close()
        link = null
    }

    private fun release(message: Int, diagnostic: String? = null) {
        running = false
        stopping = false
        main.removeCallbacks(stop)
        timer?.close()
        timer = null
        closeAttempt()
        tunnel?.close()
        tunnel = null
        window = null
        secret = null
        dnsServers = emptyList()
        retries = 0
        recoveries = 0
        waitingFor = 0
        recoveryReason = null
        lastIssue = null
        if (monitoring) cm.unregisterNetworkCallback(monitor)
        monitoring = false
        if (watchingAware) unregisterReceiver(availability)
        watchingAware = false
        Link.show(message, diagnostic = diagnostic)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (running) release(R.string.idle)
        super.onDestroy()
    }

    companion object {
        internal const val STOP = "io.github.gys0821.wgni.STOP"
        private val RETRY_SECONDS = intArrayOf(1, 2, 4, 8, 15, 30)
        private const val SETUP_TIMEOUT = 120000L
    }
}
