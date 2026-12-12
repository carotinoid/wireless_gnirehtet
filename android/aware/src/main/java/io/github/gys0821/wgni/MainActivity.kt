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
internal object Link {
    var message = R.string.idle
        private set
    var provider: Boolean? = null
        private set
    var code: String? = null
        private set
    var diagnostic: String? = null
        private set
    var listener: (() -> Unit)? = null

    fun show(status: Int, host: Boolean? = null, secret: String? = null, diagnostic: String? = null) {
        message = status
        provider = host
        code = secret
        this.diagnostic = diagnostic
        listener?.invoke()
    }
}

class MainActivity : Activity() {
    private val roles by lazy { findViewById<RadioGroup>(R.id.roles) }
    private val host get() = roles.checkedRadioButtonId == R.id.provider
    private val toggle by lazy { findViewById<Button>(R.id.toggle) }
    private val input by lazy { findViewById<EditText>(R.id.code) }
    private val permission = if (Build.VERSION.SDK_INT >= 33) NEARBY_WIFI_DEVICES else ACCESS_FINE_LOCATION
    private fun text(id: Int) = findViewById<TextView>(id)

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
        roles.setOnCheckedChangeListener { _, _ -> render() }
        toggle.setOnClickListener {
            if (Link.provider != null) {
                stopService(Intent(this, LinkService::class.java))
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
            if (PairCode.parse(input.text.toString()) == null) {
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
        val secret = if (host) PairCode.generate() else PairCode.parse(input.text.toString())
        if (secret == null) {
            Link.show(R.string.invalid_key)
            return
        }
        try {
            startForegroundService(Intent(this, LinkService::class.java)
                .putExtra("host", host).putExtra("code", secret))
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
        render()
    }

    override fun onStop() {
        Link.listener = null
        text(R.id.key).text = ""
        super.onStop()
    }

    private fun render() {
        val running = Link.provider != null
        if (running) roles.check(if (Link.provider == true) R.id.provider else R.id.receiver)
        for (i in 0 until roles.childCount) roles.getChildAt(i).isEnabled = !running
        val unavailable = if (running) null else awareError()
        val hasDiagnostic = Link.diagnostic != null
        text(R.id.state).setText(if (hasDiagnostic) Link.message else unavailable ?: Link.message)
        text(R.id.diagnostic).apply {
            text = Link.diagnostic
            visibility = if (hasDiagnostic) View.VISIBLE else View.GONE
        }
        toggle.isEnabled = unavailable == null
        toggle.setText(when {
            running -> R.string.stop
            host -> R.string.start_provider
            else -> R.string.start_receiver
        })
        text(R.id.help).apply {
            visibility = if (running) View.GONE else View.VISIBLE
            setText(when {
                hasDiagnostic && unavailable != null -> unavailable
                host -> R.string.provide_help
                else -> R.string.receive_help
            })
        }
        val showing = Link.code != null && host
        val entering = !host && !running
        text(R.id.key_label).visibility = if (showing || entering) View.VISIBLE else View.GONE
        input.visibility = if (entering) View.VISIBLE else View.GONE
        text(R.id.key).apply {
            visibility = if (showing) View.VISIBLE else View.GONE
            text = Link.code?.chunked(4)?.joinToString(" ")
        }
    }
}
