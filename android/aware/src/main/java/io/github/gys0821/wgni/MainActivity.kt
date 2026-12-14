package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.VpnService
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.*

internal fun Context.awareError(): Int? = when {
    !packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) -> R.string.unsupported
    getSystemService(WifiAwareManager::class.java)?.isAvailable != true -> R.string.unavailable
    else -> null
}

// Main-thread state. Keep the code out of notifications, saved instance state and logs.
// 状态由主线程管理。不要将配对代码写入通知、保存的实例状态或日志。
internal object Link {
    var message = R.string.idle
        private set
    var provider: Boolean? = null
        private set
    var code: String? = null
        private set
    var diagnostic: String? = null
        private set
    var fixed = false
        private set
    var frequencies: List<Int> = emptyList()
        private set
    var recoveries = 0
        private set
    var recoveryReason: String? = null
        private set
    var activeSince: Long? = null
        private set
    var deadlineMs: Long? = null
    var changeTimer: ((Int) -> Unit)? = null
    var timerPending = false
    var lastResponse: (() -> Long?)? = null
    var listener: (() -> Unit)? = null

    fun updateFrequencies(values: List<Int>) {
        // Android may report the new channel before a recovering transfer is active.
        // 在传输恢复前，Android 就可能报告新信道。
        if (provider == null) return
        val reported = values.filter { it > 0 }.distinct()
        if (reported == frequencies) return
        frequencies = reported
        listener?.invoke()
    }

    fun updateRecovery(count: Int, reason: String?) {
        if (provider == null || (recoveries == count && recoveryReason == reason)) return
        recoveries = count
        recoveryReason = reason
        listener?.invoke()
    }

    fun show(status: Int, host: Boolean? = null, secret: String? = null, diagnostic: String? = null, fixed: Boolean = false) {
        val active = host != null && (status == R.string.active || status == R.string.dns_delay)
        if (host != true || !fixed) {
            deadlineMs = null
            changeTimer = null
            timerPending = false
        }
        if (host == null || host != provider) {
            recoveries = 0
            recoveryReason = null
            frequencies = emptyList()
            activeSince = null
        }
        if (active) {
            if (activeSince == null) activeSince = SystemClock.elapsedRealtime()
        } else {
            activeSince = null
            lastResponse = null
            if (status != R.string.connecting) frequencies = emptyList()
        }
        message = status
        provider = host
        this.fixed = fixed
        code = if (fixed) null else secret
        this.diagnostic = diagnostic
        listener?.invoke()
    }
}

class MainActivity : Activity() {
    private val roles by lazy { findViewById<RadioGroup>(R.id.roles) }
    private val host get() = roles.checkedRadioButtonId == R.id.provider
    private val modes by lazy { findViewById<RadioGroup>(R.id.modes) }
    private val fixed get() = modes.checkedRadioButtonId == R.id.fixed
    private val options by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, options) }
    private lateinit var codes: FixedCodes
    private lateinit var timer: TimerControls
    private val dialogs by lazy { CodeDialogs(this, codes) }
    private val toggle by lazy { findViewById<Button>(R.id.toggle) }
    private val input by lazy { findViewById<EditText>(R.id.code) }
    private val permission = if (Build.VERSION.SDK_INT >= 33) NEARBY_WIFI_DEVICES else ACCESS_FINE_LOCATION
    private fun text(id: Int) = findViewById<TextView>(id)
    private val timing by lazy { text(R.id.link_timing) }
    private val tick = Runnable { renderTiming() }
    private var resumed = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.main)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            insets
        }
        codes = FixedCodes(this)
        timer = TimerControls(this, { codes }, ::render)
        roles.check(if (options.getBoolean("host", true)) R.id.provider else R.id.receiver)
        modes.check(if (options.getBoolean("fixed", false)) R.id.fixed else R.id.once)
        val selection = RadioGroup.OnCheckedChangeListener { _, _ ->
            if (Link.provider == null) {
                input.text.clear()
                options.edit().putBoolean("host", host).putBoolean("fixed", fixed).apply()
                Link.show(R.string.idle)
            }
        }
        roles.setOnCheckedChangeListener(selection)
        modes.setOnCheckedChangeListener(selection)
        text(R.id.reveal).setOnClickListener { dialogs.reveal(host) }
        text(R.id.edit).setOnClickListener { dialogs.edit(host) }
        text(R.id.forget).setOnClickListener { dialogs.forget(host) }
        text(R.id.dns_edit).setOnClickListener { if (!host) dns.edit() }
        toggle.setOnClickListener {
            if (Link.provider != null) {
                // Release TUN immediately even if Android still has this VPN service bound.
                // 即使 Android 仍绑定此 VPN 服务，也要立即释放 TUN。
                startService(Intent(this, LinkService::class.java).setAction(LinkService.STOP))
            } else if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                val required = if (Build.VERSION.SDK_INT >= 33) {
                    arrayOf(NEARBY_WIFI_DEVICES, POST_NOTIFICATIONS)
                } else {
                    arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
                }
                requestPermissions(required, 1)
            } else begin()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1 || Link.provider != null) return
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) begin()
        else Link.show(R.string.permission)
    }

    private fun begin() {
        awareError()?.let { Link.show(it); return }
        if (Build.VERSION.SDK_INT < 33 && getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
            Link.show(R.string.permission)
            return
        }
        if (!host) {
            if (!fixed && PairCode.parse(input.text.toString()) == null) {
                Link.show(R.string.invalid_key)
                return
            }
            val consent = VpnService.prepare(this)
            if (consent != null) {
                startActivityForResult(consent, 2)
                return
            }
        }
        launch()
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != 2 || Link.provider != null) return
        if (result == RESULT_OK && !host) launch() else Link.show(R.string.vpn_permission)
    }

    private fun launch() {
        val intent = Intent(this, LinkService::class.java)
            .putExtra("host", host).putExtra("fixed", fixed)
        if (host && fixed && timer.selected && !timer.prepare(intent)) return
        if (!fixed) {
            val secret = if (host) PairCode.generate() else PairCode.parse(input.text.toString())
            if (secret == null) {
                Link.show(R.string.invalid_key)
                return
            }
            intent.putExtra("code", secret)
        }
        try {
            startForegroundService(intent)
            timer.clearPin()
            input.text.clear()
        } catch (_: RuntimeException) {
            Link.show(R.string.failed)
        }
    }

    override fun onStart() {
        super.onStart()
        Link.listener = ::render
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        render()
    }

    override fun onPause() {
        resumed = false
        timing.removeCallbacks(tick)
        timer.dismiss()
        dialogs.dismiss()
        dns.dismiss()
        super.onPause()
    }

    override fun onStop() {
        Link.listener = null
        text(R.id.key).text = ""
        super.onStop()
    }

    private fun renderTiming() {
        timing.removeCallbacks(tick)
        val since = Link.activeSince
        val deadline = Link.deadlineMs
        if (!resumed || (since == null && deadline == null)) {
            timing.visibility = View.GONE
            timing.text = ""
            return
        }
        val now = SystemClock.elapsedRealtime()
        val connection = since?.let {
            val elapsed = DateUtils.formatElapsedTime((now - it) / 1000)
            val age = Link.lastResponse?.invoke()
            if (age == null) getString(R.string.link_duration, elapsed)
            else getString(R.string.link_response, elapsed, age.coerceAtLeast(0) / 1000)
        }
        val countdown = deadline?.let {
            val seconds = ((it - now).coerceAtLeast(0) + 999) / 1000
            getString(R.string.timer_remaining, DateUtils.formatElapsedTime(seconds))
        }
        timing.text = listOfNotNull(connection, countdown).joinToString("\n")
        timing.visibility = View.VISIBLE
        // Align the next tick with the deadline even after a late UI refresh.
        // 即使界面刷新延迟，下次刷新也对齐截止时间的整秒边界。
        val remaining = deadline?.minus(SystemClock.elapsedRealtime())
        if (remaining == null) timing.postDelayed(tick, 1000)
        else if (remaining > 0) timing.postDelayed(tick, (remaining - 1) % 1000 + 1)
    }

    private fun channel(mhz: Int): String {
        val band = when (mhz) {
            in 2400..2499 -> "2.4"
            in 4900..5924 -> "5"
            in 5925..7125 -> "6"
            else -> return getString(R.string.link_mhz, mhz)
        }
        return getString(R.string.link_channel, band, mhz)
    }

    private fun renderDetails() {
        renderTiming()
        val lines = mutableListOf<String>()
        if (Link.activeSince != null) {
            if (Link.frequencies.isNotEmpty()) {
                lines.add(getString(R.string.link_frequency, Link.frequencies.joinToString(", ", transform = ::channel)))
            }
            if (Link.recoveries > 0) {
                lines.add(getString(R.string.link_recoveries, Link.recoveries))
                Link.recoveryReason?.let { lines.add(getString(R.string.link_last_issue, it)) }
            }
        }
        text(R.id.link_details).apply {
            visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
            text = lines.joinToString("\n")
        }
    }

    private fun render() {
        val running = Link.provider != null
        if (running) {
            roles.check(if (Link.provider == true) R.id.provider else R.id.receiver)
            modes.check(if (Link.fixed) R.id.fixed else R.id.once)
        }
        for (group in listOf(roles, modes)) {
            for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = !running
        }
        timer.render(host && fixed, running)
        val saved = fixed && codes.exists(host)
        findViewById<View>(R.id.fixed_controls).visibility = if (fixed) View.VISIBLE else View.GONE
        text(R.id.saved_status).setText(when {
            !saved -> R.string.fixed_missing
            host -> R.string.fixed_saved_host
            else -> R.string.fixed_saved_receiver
        })
        text(R.id.reveal).visibility = if (saved) View.VISIBLE else View.GONE
        text(R.id.edit).apply {
            visibility = if (running) View.GONE else View.VISIBLE
            setText(if (saved) R.string.edit_code else R.string.set_code)
        }
        text(R.id.forget).visibility = if (saved && !running) View.VISIBLE else View.GONE
        text(R.id.safety).setText(if (fixed) R.string.fixed_notice else R.string.safety)
        val unavailable = if (running) null else awareError()
        val hasDiagnostic = Link.diagnostic != null
        val showResult = hasDiagnostic || Link.message == R.string.timer_expired || Link.message == R.string.timer_relay_lost
        text(R.id.state).setText(if (showResult) Link.message else unavailable ?: Link.message)
        renderDetails()
        text(R.id.diagnostic).apply {
            text = Link.diagnostic
            visibility = if (hasDiagnostic) View.VISIBLE else View.GONE
        }
        if (running || host) dns.dismiss()
        val summary = if (host) null else dns.summary()
        findViewById<View>(R.id.dns_controls).visibility = if (host) View.GONE else View.VISIBLE
        text(R.id.dns_summary).text = summary ?: getString(R.string.dns_needs_edit)
        text(R.id.dns_edit).visibility = if (running) View.GONE else View.VISIBLE
        toggle.isEnabled = running || (unavailable == null && (!fixed || saved) && (host || summary != null))
        toggle.setText(when {
            running && host && fixed -> R.string.stop_allowing
            running -> R.string.stop
            host && fixed -> R.string.allow
            host -> R.string.start_provider
            else -> R.string.start_receiver
        })
        text(R.id.help).apply {
            visibility = if (running) View.GONE else View.VISIBLE
            setText(when {
                showResult && unavailable != null -> unavailable
                fixed && host && timer.selected -> R.string.timer_help
                fixed && host -> R.string.fixed_provider_help
                fixed -> R.string.fixed_receiver_help
                host -> R.string.provide_help
                else -> R.string.receive_help
            })
        }
        val showing = Link.code != null && host
        val entering = !fixed && !host && !running
        text(R.id.key_label).visibility = if (showing || entering) View.VISIBLE else View.GONE
        input.visibility = if (entering) View.VISIBLE else View.GONE
        text(R.id.key).apply {
            visibility = if (showing) View.VISIBLE else View.GONE
            text = Link.code?.chunked(4)?.joinToString(" ")
        }
    }
}
