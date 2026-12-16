package io.github.gys0821.wgni

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.*
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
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
    private var window: Long? = null
    private val resumable get() = !host && window != null && (fixed || switching != null)
    private var secret: String? = null
    private var running = false
    private var stopping = false
    private var monitoring = false
    private var watchingRadio = false
    // AUTO is a provider policy. The active transport always names one radio.
    private var auto = false
    private var autoEnhanced = false
    private var skipClassic = false
    private var receivedOffers = emptySet<Transport>()
    private var pendingSwitch: Transport? = null
    private var switching: TransportSwitch? = null
    private var transport = Transport.AWARE
    // Only for recovery of an authenticated fixed session.
    private var classicProvider: BluetoothDevice? = null
    private var useSavedClassic = false
    private val bluetooth get() = transport.isBluetooth
    private val unavailable get() = when {
        transport == Transport.AUTO -> R.string.auto_unavailable
        bluetooth -> R.string.bt_disabled
        else -> R.string.unavailable
    }
    private var link: Closeable? = null
    private val enhanced get() = if (auto) autoEnhanced else bluetooth || (link as? AwareLink)?.enhanced == true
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
    private val history by lazy { ConnectionLog(this) }
    private var logSession = 0L
    private var stage = Stage.PREPARE
    private var replyTimeouts = 0
    private var dnsMonitor: DnsMonitor? = null
    private var quality = QualityWatch()
    private val poll = object : Runnable {
        override fun run() {
            if (!active || stopping) return
            checkQuality()
            main.postDelayed(this, 5_000)
        }
    }

    private fun checkQuality() {
        val traffic = transfer?.sample() ?: return
        val dns = dnsMonitor?.sample()
        val events = quality.update(SystemClock.elapsedRealtime(), !host, traffic, dns)
        for (event in events) record(event, snapshot = snapshot().copy(traffic = traffic, dns = dns))
    }

    private var stopMessage = R.string.idle
    private val stop = Runnable { finish(stopMessage) }
    private val timeout = Runnable { endAttempt(if (fixed) R.string.fixed_timeout else R.string.timeout) }
    private fun current(attempt: Long) = running && !stopping && generation == attempt

    private fun snapshot(error: Exception? = null): Snapshot {
        val power = getSystemService(PowerManager::class.java)!!
        return Snapshot(
            transport = transport, stage = stage, route = if (host) runCatching { route() }.getOrNull() else null,
            interactive = power.isInteractive, saving = power.isPowerSaveMode, idle = power.isDeviceIdleMode,
            elapsedMs = Link.activeSince?.takeIf { active }?.let { SystemClock.elapsedRealtime() - it },
            channels = Link.frequencies, traffic = transfer?.sample(), dns = dnsMonitor?.sample(),
            replyTimeouts = replyTimeouts, error = ErrorInfo.from(error) ?: timer?.failureInfo,
            rate = if (active) quality.recentRate(SystemClock.elapsedRealtime()) else null
        )
    }

    private fun record(event: LogEvent, reason: Int? = null, fault: Fault? = null, value: Long = 0,
                       snapshot: Snapshot? = null, method: Transport = transport) {
        history.record(host, fixed, event, reason, fault, value, logSession, snapshot, transport = method)
    }

    private val labels get() = AppLanguage.localized(this)
    private val languageChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppLanguage.KEY && running) updateNotification(resumable && !active)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running) updateNotification(resumable && !active)
    }

    override fun onCreate() {
        super.onCreate()
        codes = FixedCodes(this)
        if (Build.VERSION.SDK_INT < 33) {
            getSharedPreferences("choices", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(languageChanged)
        }
    }

    private fun route() = Route.from(cm.getNetworkCapabilities(cm.activeNetwork))
    private fun mobile() = route() == Route.CELLULAR

    private val monitor = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = checkRoute(Route.NONE)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkRoute(Route.from(caps))
        private fun checkRoute(reported: Route) {
            main.post {
                if (!running || stopping || !monitoring) return@post
                val current = route()
                // Preserve brief changes even when the default route has already recovered.
                // Only the current route can interrupt the session.
                if (reported != current && reported != Route.CELLULAR) {
                    record(LogEvent.ROUTE_CHANGED, snapshot = snapshot().copy(route = reported))
                }
                if (current == Route.CELLULAR) {
                    if (waitingFor == R.string.mobile_wait) startAttempt()
                } else if (accepting) {
                    if (waitingFor == R.string.mobile_wait && lastRoute != current) {
                        record(LogEvent.ROUTE_CHANGED, snapshot = snapshot())
                    }
                    pauseUntil(R.string.mobile_wait)
                } else finish(R.string.mobile)
                lastRoute = current
            }
        }
    }
    private var lastRoute: Route? = null

    private fun availableMethods(): Set<Transport> {
        val all = autoMethods()
        return if (skipClassic) all - Transport.CLASSIC else all
    }

    private fun radioError(): Int? {
        if (transport == Transport.AUTO) return if (host && availableMethods().isNotEmpty()) null else R.string.auto_unavailable
        if (bluetooth && !hasTransportPermissions(transport, host)) return R.string.bt_permission
        return transportError(transport, host)
    }

    private val availability = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running || stopping || !watchingRadio) return
            // Losing an unused radio must not end a different active link.
            val provider = link as? AutoProvider
            if (provider != null && provider.chosen == null) {
                refreshProvider()
                return
            }
            if (provider != null && active) {
                Link.offered = provider.offered.intersect(availableMethods())
                Link.listener?.invoke()
            }
            // Read the adapter state directly, ignoring the broadcast payload.
            val error = radioError()
            if (error != null) {
                if (switching != null && !host && !active) {
                    if (transport == switching?.to) rollback.run() else endAttempt(error)
                    return
                }
                when {
                    auto && accepting && active && error == unavailable ->
                        disconnected(if (bluetooth) Fault.BT_LOST else Fault.AWARE_SESSION)
                    error == unavailable && (accepting || resumable) -> pauseUntil(error)
                    else -> finish(error)
                }
            } else if (waitingFor == unavailable) startAttempt()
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
            transport = intent?.getStringExtra("transport")?.let(Transport::valueOf) ?: Transport.AWARE
            auto = host && transport == Transport.AUTO
            skipClassic = auto && intent?.getBooleanExtra("skipClassic", false) == true
            useSavedClassic = !host && fixed && transport == Transport.CLASSIC &&
                intent?.getBooleanExtra("savedClassic", false) == true
            Link.transport = transport
            // On Android 11 Bluetooth scans count as location access, including
            // when reconnecting after the user has left the activity.
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (Build.VERSION.SDK_INT == 30 && bluetooth && !host) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            startForeground(1, notification(), types)
            stage = Stage.PREPARE
            replyTimeouts = 0
            logSession = history.begin(host, fixed, transport)
            Link.inspect = { snapshot() }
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
            radioError()?.let { finish(it); return START_NOT_STICKY }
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
                val addresses = DnsSettings.load(getSharedPreferences("choices", MODE_PRIVATE)).servers()
                if (addresses == null) {
                    finish(Fault.DNS_CONFIG.message, Fault.DNS_CONFIG)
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
                        if (running && !host && tunnel === session) finish(fault.message, fault, error)
                    }
                }
                tunnel = session
            }
            beginSession()
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            finish(R.string.failed, error = e)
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
        session.connect(pin) {
            Link.changeTimer = session::change
            recordTimer(session)
            beginSession()
        }
    }

    private fun recordTimer(session: ShareTimer) {
        val deadline = session.deadlineMs
        if (deadline == null) record(LogEvent.TIMER_OFF)
        else record(LogEvent.TIMER_SET, value = System.currentTimeMillis() + deadline - SystemClock.elapsedRealtime())
    }

    private fun timerChanged() {
        val session = timer ?: return
        if (!running || stopping) return
        Link.timerPending = session.updating
        Link.deadlineMs = session.deadlineMs
        if (!session.updating) {
            recordTimer(session)
            updateNotification(recovering = false)
        }
        Link.listener?.invoke()
    }

    private fun beginSession() {
        try {
            if (host) {
                cm.registerDefaultNetworkCallback(monitor, main)
                monitoring = true
                window = SecureRandom().nextLong()
            }
            if (fixed || bluetooth || auto || !host) {
                val filter = IntentFilter().apply {
                    if (auto || !host || bluetooth) addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    if (auto || !host || !bluetooth) addAction(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    // The Bluetooth state broadcast comes from a separate privileged UID.
                    registerReceiver(availability, filter, if (bluetooth || auto || !host) RECEIVER_EXPORTED else RECEIVER_NOT_EXPORTED)
                } else registerReceiver(availability, filter)
                watchingRadio = true
            }
            if (!accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
            startAttempt()
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            finish(R.string.failed, error = e)
        }
    }

    private fun requestStop(message: Int) {
        if (!running || stopping) return
        if (host && active && enhanced) {
            // Allow the peer to receive STOP before closing the relay and the link.
            stopping = true
            Link.changeTimer = null
            Link.listener?.invoke()
            stopMessage = message
            transfer?.requestStop()
            main.postDelayed(stop, 300)
        } else finish(message)
    }

    internal fun vpnBuilder(network: Network?, servers: List<InetAddress>): Builder {
        require(servers.isNotEmpty())
        val builder = Builder().setSession(labels.getString(R.string.app_name))
            .addAddress(InetAddresses.parseNumericAddress("10.0.0.2"), 32)
            .addRoute(InetAddresses.parseNumericAddress("0.0.0.0"), 0)
            .setMtu(1500).setBlocking(false)
        // Only Aware has an IP socket and a corresponding Android Network.
        if (network != null) builder.setUnderlyingNetworks(arrayOf(network))
        servers.forEach { builder.addDnsServer(it) }
        return builder
    }

    private fun startAttempt(rediscovery: Boolean = false) {
        if (timer?.expired == true) {
            requestStop(R.string.timer_expired)
            return
        }
        val move = switching
        val code = move?.secret ?: secret ?: return
        if (auto) {
            transport = Transport.AUTO
            Link.transport = transport
            updateNotification(recovering = false)
        }
        main.removeCallbacks(retry)
        val previousWait = waitingFor
        if (accepting && previousWait != 0) lastIssue = null
        waitingFor = 0
        val attempt = generation
        try {
            if (!host && move != null && Build.VERSION.SDK_INT == 30) {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    (if (bluetooth) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                startForeground(1, notification(), types)
            }
            radioError()?.let {
                if (move != null && !host) {
                    if (transport == move.to) rollback.run() else endAttempt(it)
                    return
                }
                if (it == unavailable && (accepting || resumable)) pauseUntil(it, previousWait) else finish(it)
                return
            }
            if (host && !mobile()) {
                if (accepting) pauseUntil(R.string.mobile_wait, previousWait) else finish(R.string.mobile)
                return
            }
            stage = Stage.DISCOVERY
            if (!rediscovery) replyTimeouts = 0
            if (move != null) {
                Link.show(R.string.switching, host, fixed = fixed)
            } else if (resumable) {
                // Each new scan has its own deadline. A silent publisher cannot
                // leave discovery stuck forever, even if Android sends no error.
                main.postDelayed(timeout, SETUP_TIMEOUT)
                record(LogEvent.RECONNECTING, value = retries.coerceAtLeast(1).toLong())
                Link.show(R.string.recovering, false, diagnostic = labels.getString(
                    R.string.recovery_attempt, retries.coerceAtLeast(1), lastIssue.orEmpty()), fixed = true)
            } else {
                if (accepting) record(LogEvent.STANDBY)
                else if (!rediscovery) record(LogEvent.SEARCH)
                Link.show(if (accepting) R.string.fixed_waiting else R.string.waiting, host,
                    if (host && !fixed) code else null, diagnostic = lastIssue, fixed = fixed)
            }
            if (auto) {
                startProvider(attempt, code)
                return
            }
            val progress = {
                if (current(attempt)) {
                    // The peer setup timeout is independent of A’s sharing timer.
                    if (accepting) main.postDelayed(timeout, SETUP_TIMEOUT)
                    stage = Stage.PATH
                    record(LogEvent.CONNECTING)
                    if (!resumable) Link.show(R.string.connecting, host, fixed = fixed)
                }
            }
            if (bluetooth) {
                startBluetooth(attempt, code, progress)
                return
            }
            val next = AwareLink(this, main, host, code, fixed,
                frequencies = { if (current(attempt)) Link.updateFrequencies(it) },
                waitingReply = { if (current(attempt)) stage = Stage.REPLY },
                progress = progress,
                rediscover = { fault ->
                    if (current(attempt) && fixed && !host) {
                        stage = Stage.REPLY
                        replyTimeouts++
                        if (resumable) disconnected(fault)
                        else {
                            // Keep the first timeout and a count without filling the log on every scan.
                            if (replyTimeouts == 1) record(LogEvent.REPLY_DELAY, fault = fault, snapshot = snapshot())
                            // Before first connection, keep the original deadline.
                            generation++
                            link?.close()
                            link = null
                            startAttempt(rediscovery = true)
                        }
                    }
                },
                ready = { network, local, peer ->
                    if (current(attempt)) {
                        stage = Stage.TRANSFER
                        if (resumable && !enhanced) {
                            // Never silently drop the pinned allowance on a retry.
                            finish(Fault.WINDOW_CHANGED.message, Fault.WINDOW_CHANGED)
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
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            endAttempt(R.string.failed, error = e)
        }
    }

    // One failed listener must not tear down another radio's discovery or
    // authenticated session. Retry missing listeners without resetting B's
    // setup deadline, the code, the sharing window or the timer.
    private val reopenMethods = Runnable { refreshProvider() }

    private fun refreshProvider() {
        val provider = link as? AutoProvider ?: return
        if (!running || stopping || provider.chosen != null) return
        val all = availableMethods()
        val methods = switching?.let { all.intersect(it.methods) } ?: all
        provider.refresh(methods)
        if (methods.isEmpty() && currentProvider(provider) && !main.hasCallbacks(reopenMethods)) {
            main.postDelayed(reopenMethods, 15_000)
        }
    }

    private fun currentProvider(provider: AutoProvider) =
        running && !stopping && link === provider && provider.chosen == null

    private fun startProvider(attempt: Long, code: String) {
        val all = availableMethods()
        lateinit var provider: AutoProvider
        // A normal connection offers the listeners still available after setup.
        // A handover listens only on two radios, but can offer all for the next move.
        val extra = if (switching == null) emptySet() else all
        provider = AutoProvider(this, main, code, fixed, requireNotNull(window), extra,
            listening = { methods ->
                if (currentProvider(provider)) {
                    Link.offered = methods
                    when {
                        switching != null -> Link.listener?.invoke()
                        methods.isEmpty() -> Link.show(R.string.auto_unavailable, true, secret, fixed = fixed)
                        Link.message == R.string.auto_unavailable -> Link.show(
                            if (fixed) R.string.fixed_waiting else R.string.waiting, true, secret, fixed = fixed)
                        else -> Link.listener?.invoke()
                    }
                }
            },
            progress = { method ->
                if (currentProvider(provider)) record(LogEvent.CONNECTING, method = method)
            },
            selected = { method, task, upgraded ->
                if (current(attempt)) {
                    main.removeCallbacks(reopenMethods)
                    transport = method
                    Link.transport = method
                    Link.offered = provider.offered.intersect(availableMethods())
                    autoEnhanced = upgraded
                    transfer = task
                    stage = Stage.TRANSFER
                    Link.show(if (switching != null) R.string.switching else R.string.connecting,
                        true, fixed = fixed)
                }
            },
            frequencies = { if (current(attempt)) Link.updateFrequencies(it) },
            connected = { if (current(attempt)) connected(null, autoEnhanced, null) },
            checkQuality = { if (current(attempt) && active) checkQuality() },
            requestSwitch = { if (current(attempt) && active) answerSwitch(it) },
            failed = { method, reason, fault, error ->
                if (current(attempt)) {
                    if (provider.chosen != null) {
                        if (fault == null) endAttempt(reason, error = error) else disconnected(fault, error)
                    } else {
                        record(LogEvent.METHOD_FAILED, reason, fault, snapshot = snapshot(error).copy(transport = method),
                            method = method)
                        if (!main.hasCallbacks(reopenMethods)) main.postDelayed(reopenMethods, 5_000)
                    }
                }
            })
        link = provider
        provider.start(switching?.let { all.intersect(it.methods) } ?: all)
    }

    private val replyDeadline = Runnable {
        val target = pendingSwitch
        if (target != null && transfer?.cancelSwitch(target) == true) declined(target)
    }

    private fun enableSwitch(attempt: Long) {
        if (transport !in receivedOffers || receivedOffers.size < 2 || window == null) return
        Link.switchOptions = receivedOffers
        Link.switchTransport = choose@{ target ->
            if (!current(attempt) || !active || pendingSwitch != null || target == transport ||
                target !in receivedOffers || target == Transport.AUTO) return@choose
            val usable = hasTransportPermissions(target, false) && transportError(target, false) == null &&
                (target != Transport.AWARE || awareLocationEnabled())
            if (!usable || transfer?.requestSwitch(target) != true) {
                declined(target)
                return@choose
            }
            pendingSwitch = target
            Link.switchTransport = null
            Link.listener?.invoke()
            main.postDelayed(replyDeadline, 10_000)
        }
    }

    private fun declined(target: Transport) {
        pendingSwitch = null
        main.removeCallbacks(replyDeadline)
        record(LogEvent.SWITCH_FAILED, R.string.switch_failed, method = target)
        enableSwitch(generation)
        Link.show(R.string.active, false, diagnostic = labels.getString(R.string.switch_failed), fixed = fixed)
    }

    private fun answerSwitch(target: Transport) {
        val task = transfer ?: return
        val attempt = generation
        if (pendingSwitch != null || target == transport || target !in availableMethods()) {
            task.rejectSwitch(target)
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, method = target)
            return
        }
        // Keep the old stream alive until its serialized writer has sent the
        // response. If B closes first, disconnected() completes this transition.
        pendingSwitch = target
        val queued = task.confirmSwitch(target) {
            main.postDelayed({
                if (current(attempt) && active && pendingSwitch == target) beginSwitch(target)
            }, 200)
        }
        if (!queued) pendingSwitch = null
    }

    private fun beginSwitch(target: Transport) {
        val move = TransportSwitch(transport, target, requireNotNull(secret), requireNotNull(window))
        switching = move
        record(LogEvent.SWITCHING, method = target)
        // Detach only the old stream. The TUN discards traffic until the new
        // authenticated channel has proved that it belongs to this window.
        closeAttempt()
        transport = if (host) Transport.AUTO else target
        Link.transport = transport
        Link.show(R.string.switching, host, fixed = fixed)
        if (!host) main.postDelayed(rollback, 45_000)
        main.postDelayed(switchDeadline, 90_000)
        if (host) startAttempt() else main.postDelayed(retry, 600)
    }

    private val rollback = Runnable {
        val move = switching
        if (move != null && !host && !active && !stopping && transport != move.from) {
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, snapshot = snapshot())
            closeAttempt()
            transport = move.from
            Link.transport = transport
            startAttempt()
        }
    }

    private val switchDeadline = Runnable {
        val move = switching
        if (move != null && !active && !stopping) {
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, snapshot = snapshot().copy(transport = move.to),
                method = move.to)
            clearSwitch()
            if (fixed) endAttempt(R.string.switch_failed)
            else finish(R.string.switch_failed)
        }
    }

    private fun clearSwitch() {
        main.removeCallbacks(rollback)
        main.removeCallbacks(switchDeadline)
        main.removeCallbacks(replyDeadline)
        pendingSwitch = null
        switching = null
    }

    private fun startBluetooth(attempt: Long, code: String, progress: () -> Unit) {
        val serviceId = BluetoothProtocol.serviceId(transport, code, fixed)
        fun failed(fault: Fault, error: Exception?) {
            if (current(attempt)) disconnected(fault, error)
        }

        fun ready(socket: BluetoothSocket) {
            if (!current(attempt)) {
                runCatching { socket.close() }
                return
            }
            stage = Stage.TRANSFER
            // BluetoothSocket lacks SO_TIMEOUT. Bound the mutual proof and
            // relay handshake without extending the original discovery deadline.
            main.postDelayed(timeout, BLUETOOTH_HANDSHAKE_MS)
            try {
                val peer = PeerStream(socket, socket.inputStream, socket.outputStream)
                val task = newTransfer(attempt, null, enhanced = true)
                transfer = task
                task.bluetooth(peer, host, transport, code, fixed)
            } catch (e: SecurityException) {
                runCatching { socket.close() }
                failed(Fault.BT_PERMISSION, e)
            } catch (e: IOException) {
                runCatching { socket.close() }
                failed(Fault.BT_CONNECT, e)
            }
        }

        if (transport == Transport.CLASSIC) {
            val classic = ClassicLink(this, main, host, serviceId, progress, ::ready, ::failed)
            link = classic
            val savedDevice = if (!host && fixed && useSavedClassic) readSavedClassicDevice() else null
            val target = if (resumable) classicProvider else savedDevice
            classic.start(target, fallbackToScan = !resumable && target != null)
        } else {
            val coded = CodedLink(this, main, host, serviceId, progress, ::ready, ::failed)
            link = coded
            coded.start()
        }
    }

    private fun readSavedClassicDevice(): BluetoothDevice? {
        val address = runCatching { codes.readClassicProvider() }.getOrNull() ?: return null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        return runCatching { adapter.getRemoteDevice(address) }.getOrNull()
    }

    private fun newTransfer(attempt: Long, network: Network?, enhanced: Boolean): Transfer {
        val servers = dnsServers
        var acceptedWindow: Long? = null
        dnsMonitor = if (host) null else DnsMonitor(servers, main) { delayed ->
            if (current(attempt) && active) {
                record(if (delayed) LogEvent.DNS_SLOW else LogEvent.DNS_OK, snapshot = snapshot())
                Link.show(if (delayed) R.string.dns_delay else R.string.active, false,
                    diagnostic = Link.diagnostic, fixed = fixed)
            }
        }
        return Transfer(
            protect = { protect(it) },
            establish = { vpnBuilder(network, servers).establish() },
            tunnel = tunnel,
            enhanced = enhanced,
            window = window,
            accepted = { acceptedWindow = it },
            onOffers = { methods -> main.post { if (current(attempt)) receivedOffers = methods } },
            onSwitch = { target -> main.post {
                if (current(attempt) && active && !host && pendingSwitch == target) beginSwitch(target)
            } },
            onRejected = { target -> main.post {
                if (current(attempt) && active && pendingSwitch == target) declined(target)
            } },
            dnsMonitor = dnsMonitor,
            checkQuality = { main.post { if (current(attempt) && active) checkQuality() } },
            active = { main.post {
                if (current(attempt)) connected(network, enhanced, acceptedWindow)
            } },
            failure = { fault, error -> main.post {
                // Both IO workers may fail when one peer disconnects.
                if (current(attempt)) disconnected(fault, error)
            } }
        )
    }

    private fun connected(network: Network?, enhanced: Boolean, acceptedWindow: Long?) {
        main.removeCallbacks(timeout)
        if (resumable) {
            // Restore the Aware network or clear the disconnected override for
            // Bluetooth. Only report recovery once Android accepts the route.
            try {
                if (!setUnderlyingNetworks(network?.let { arrayOf(it) })) {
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
            if (switching == null) recoveries++
            updateNotification(recovering = false)
        }
        val restored = resumable
        val move = switching
        clearSwitch()
        if (!host && enhanced) window = acceptedWindow
        if (!host && transport == Transport.CLASSIC) {
            val provider = (link as? ClassicLink)?.provider
            classicProvider = provider
            if (fixed) provider?.address?.let { runCatching { codes.saveClassicProvider(it) } }
        }
        active = true
        stage = Stage.ACTIVE
        quality = QualityWatch()
        retries = 0
        lastIssue = null
        val attempt = generation
        Link.reportProbe = { result, ms ->
            if (current(attempt) && active) {
                val event = when (result) {
                    ProbeResult.OK -> LogEvent.PROBE_OK
                    ProbeResult.UNAVAILABLE -> LogEvent.PROBE_SKIPPED
                    else -> LogEvent.PROBE_FAILED
                }
                record(event, snapshot = snapshot().copy(probe = result, probeMs = ms))
            }
        }
        if (!host) enableSwitch(attempt)
        val returned = move != null && transport == move.from
        val notice = when {
            returned -> labels.getString(R.string.switch_failed)
            !enhanced -> labels.getString(R.string.legacy_peer)
            else -> null
        }
        Link.show(R.string.active, host, diagnostic = notice, fixed = fixed)
        if (resumable) Link.updateRecovery(recoveries, recoveryReason)
        val event = when {
            returned -> LogEvent.SWITCH_FAILED
            move != null -> LogEvent.SWITCHED
            restored -> LogEvent.RECOVERED
            else -> LogEvent.CONNECTED
        }
        record(event, reason = if (enhanced) null else R.string.legacy_peer, snapshot = snapshot())
        if (auto || move != null) updateNotification(recovering = false)
        if (transfer != null) poll.run()
    }

    private fun disconnected(fault: Fault, error: Exception? = null) {
        // B can detach as soon as it reads our acknowledgement, before the
        // writer completion reaches the main queue.
        if (host && active && pendingSwitch != null && fault != Fault.REMOTE_STOP) {
            beginSwitch(requireNotNull(pendingSwitch))
            return
        }
        when (fault) {
            Fault.BT_PERMISSION -> {
                finish(fault.message, fault, error)
                return
            }
            Fault.REMOTE_STOP, Fault.WINDOW_CHANGED, Fault.VPN_PROTECT, Fault.VPN_START,
            Fault.VPN_READ, Fault.VPN_WRITE, Fault.DNS_CONFIG -> if (!host) {
                finish(fault.message, fault, error)
                return
            }
            else -> Unit
        }
        val left = active && (fault == Fault.PEER_READ || fault == Fault.PEER_WRITE ||
            fault == Fault.DATA_LOST || fault == Fault.REMOTE_STOP)
        val relay = fault == Fault.RELAY_CONNECT || fault == Fault.RELAY_ID ||
            fault == Fault.RELAY_READ || fault == Fault.RELAY_WRITE
        endAttempt(if (relay && accepting) R.string.relay_wait else fault.message, fault, error, left)
    }

    // Keep the foreground allowance or the receiver VPN alive. A network
    // callback normally wakes us, with a slow fallback for missed broadcasts.
    private fun pauseUntil(reason: Int, previousWait: Int = 0) {
        if (waitingFor == reason) return
        // Periodic availability checks are not new transitions.
        val loss = if (reason == R.string.bt_disabled && active) Fault.BT_LOST else null
        if (previousWait != reason) record(LogEvent.PAUSED, reason, loss, snapshot = snapshot())
        if (active && resumable) {
            recoveryReason = (loss ?: Fault.AWARE_SESSION).diagnostic(false)
            retries = 1
        }
        closeAttempt()
        waitingFor = reason
        lastIssue = labels.getString(reason)
        Link.show(if (host) reason else R.string.recovering, host,
            diagnostic = if (host) null else lastIssue, fixed = fixed)
        main.postDelayed(retry, 30_000L)
    }

    private fun endAttempt(message: Int, fault: Fault? = null, error: Exception? = null, left: Boolean = false) {
        if (!running || stopping) return
        if (switching != null && !active) {
            record(LogEvent.METHOD_FAILED, message, fault, snapshot = snapshot(error))
            closeAttempt()
            main.postDelayed(retry, 1500)
            return
        }
        if ((!accepting && !resumable) || message == transport.permissionError || message == R.string.unsupported) {
            finish(message, fault, error)
            return
        }
        val diagnostic = fault?.diagnostic(host, error)
        if (active && resumable) recoveryReason = diagnostic ?: labels.getString(message)
        val details = snapshot(error)
        closeAttempt()
        lastIssue = if (left && accepting) null else listOfNotNull(labels.getString(message), diagnostic).joinToString("\n")
        val delay = RETRY_SECONDS[retries.coerceAtMost(RETRY_SECONDS.lastIndex)]
        retries++
        record(if (accepting) LogEvent.RETURN else LogEvent.RETRY, message, fault, delay.toLong(), details)
        if (accepting) {
            Link.show(R.string.fixed_restarting, true, diagnostic = lastIssue, fixed = true)
        } else {
            Link.show(R.string.recovering, false, diagnostic =
                labels.getString(R.string.retrying, retries, delay, lastIssue.orEmpty()), fixed = true)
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
        val labels = this.labels
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(channel, labels.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val close = PendingIntent.getService(this, 1,
            Intent(this, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(labels.getString(R.string.app_name))
            .apply { if (bluetooth || auto || switching != null) setSubText(labels.getString(transport.label)) }
            .setContentText(labels.getString(when {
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
                labels.getString(if (accepting) R.string.stop_allowing else R.string.stop), close).build())
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
    }

    override fun onRevoke() {
        main.post { if (!host) finish(R.string.vpn_permission) }
    }

    private fun finish(message: Int, fault: Fault? = null, error: Exception? = null) {
        if (!running) return
        release(message, fault, error)
        stopSelf()
    }

    private fun closeAttempt() {
        generation++
        main.removeCallbacks(poll)
        main.removeCallbacks(reopenMethods)
        main.removeCallbacks(replyDeadline)
        pendingSwitch = null
        Link.switchTransport = null
        Link.switchOptions = emptySet()
        Link.offered = emptySet()
        receivedOffers = emptySet()
        autoEnhanced = false
        Link.reportProbe = null
        dnsMonitor = null
        stage = Stage.WAITING
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        transfer?.close()
        transfer = null
        if (running && resumable && active) {
            // Keep the TUN default route, discarding packets while offline.
            // An empty array explicitly reports no current underlying network.
            runCatching { setUnderlyingNetworks(emptyArray()) }
            updateNotification(recovering = true)
        }
        active = false
        link?.close()
        link = null
    }

    private fun release(message: Int, fault: Fault? = null, error: Exception? = null, destroyed: Boolean = false) {
        val event = when {
            destroyed -> LogEvent.SERVICE_ENDED
            message == R.string.timer_expired -> LogEvent.EXPIRED
            message == R.string.idle || fault == Fault.REMOTE_STOP -> LogEvent.STOPPED
            active || resumable -> LogEvent.LOST
            else -> LogEvent.FAILED
        }
        record(event, message, fault, snapshot = snapshot(error))
        Link.inspect = null
        logSession = 0
        lastRoute = null
        running = false
        stopping = false
        main.removeCallbacks(stop)
        timer?.close()
        timer = null
        closeAttempt()
        clearSwitch()
        tunnel?.close()
        tunnel = null
        window = null
        secret = null
        classicProvider = null
        useSavedClassic = false
        dnsServers = emptyList()
        retries = 0
        recoveries = 0
        waitingFor = 0
        recoveryReason = null
        lastIssue = null
        if (monitoring) cm.unregisterNetworkCallback(monitor)
        monitoring = false
        if (watchingRadio) unregisterReceiver(availability)
        watchingRadio = false
        Link.show(message, diagnostic = fault?.diagnostic(host, error))
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (running) release(R.string.idle, destroyed = true)
        if (Build.VERSION.SDK_INT < 33) {
            getSharedPreferences("choices", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(languageChanged)
        }
        super.onDestroy()
    }

    companion object {
        internal const val STOP = "io.github.gys0821.wgni.STOP"
        private val RETRY_SECONDS = intArrayOf(1, 2, 4, 8, 15, 30)
        private const val BLUETOOTH_HANDSHAKE_MS = 20_000L
        private const val SETUP_TIMEOUT = 120000L
    }
}
