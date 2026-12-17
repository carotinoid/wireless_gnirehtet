package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView
import io.github.gys0821.wgni.ShizukuClient.Status
import java.io.Closeable

class SettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, choices) }
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private val receiverModes = mapOf(
        R.id.bt_receiver_off to AppNetworkMode.OFF,
        R.id.bt_receiver_aware to AppNetworkMode.AWARE,
        R.id.bt_receiver_shizuku to AppNetworkMode.SHIZUKU
    )
    private var shizukuObserver: Closeable? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.version).text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        val languages = findViewById<RadioGroup>(R.id.languages)
        val current = AppLanguage.selected(this)
        languages.check(AppLanguage.choices.entries.first { it.value == current }.key)
        languages.setOnCheckedChangeListener { _, id -> AppLanguage.select(this, id) }
        findViewById<Button>(R.id.dns_edit).setOnClickListener { dns.edit() }
        if (aware) {
            findViewById<View>(R.id.bt_app_settings).visibility = View.VISIBLE
            val provider = findViewById<CheckBox>(R.id.bt_app_network)
            provider.setOnClickListener {
                // Preserve B's legacy default before overwriting the shared preference for A.
                if (Link.provider == null) choices.edit()
                    .putString("bt_receiver_network", appNetworkMode().name)
                    .putBoolean("bt_app_network", provider.isChecked).apply()
                else provider.isChecked = companionEnabled()
            }
        } else findViewById<TextView>(R.id.bt_receiver_aware).setText(R.string.bt_aware_unsupported)
        for ((id, mode) in receiverModes) {
            findViewById<View>(id).setOnClickListener {
                if (Link.provider == null && it.isEnabled) {
                    choices.edit().putString("bt_receiver_network", mode.name).apply()
                }
                render()
            }
        }
        findViewById<View>(R.id.bt_shizuku_permission).setOnClickListener {
            if (Link.provider != null || appNetworkMode() != AppNetworkMode.SHIZUKU) return@setOnClickListener
            if (ShizukuClient.status() != Status.DENIED) {
                showShizukuStatus()
                return@setOnClickListener
            }
            it.isEnabled = false
            if (!ShizukuClient.requestPermission(REQUEST_SHIZUKU)) showShizukuStatus(requestFailed = true)
        }
        if (appNetworkMode() == AppNetworkMode.SHIZUKU) showShizukuStatus()
    }

    private fun render() {
        val idle = Link.provider == null
        if (!idle) dns.dismiss()
        findViewById<TextView>(R.id.dns_summary).text = dns.summary() ?: getString(R.string.dns_needs_edit)
        findViewById<TextView>(R.id.dns_note).setText(if (idle) R.string.dns_idle else R.string.dns_locked)
        findViewById<Button>(R.id.dns_edit).isEnabled = idle
        findViewById<CheckBox>(R.id.bt_app_network).apply {
            isChecked = companionEnabled()
            isEnabled = idle && aware
        }
        findViewById<View>(R.id.bt_app_locked).visibility = if (idle) View.GONE else View.VISIBLE
        val selected = appNetworkMode()
        val group = findViewById<RadioGroup>(R.id.bt_receiver_network)
        for ((id, mode) in receiverModes) {
            group.findViewById<View>(id).isEnabled = idle && (mode != AppNetworkMode.AWARE || aware)
            if (mode == selected) group.check(id)
        }
        val shizuku = selected == AppNetworkMode.SHIZUKU
        findViewById<View>(R.id.bt_shizuku_details).visibility = if (shizuku) View.VISIBLE else View.GONE
        if (shizuku) {
            if (shizukuObserver == null) shizukuObserver = ShizukuClient.observe { showShizukuStatus() }
            showShizukuStatus()
        } else stopObservingShizuku()
    }

    private fun showShizukuStatus(requestFailed: Boolean = false) {
        val status = ShizukuClient.status()
        findViewById<TextView>(R.id.bt_shizuku_status).setText(when (status) {
            Status.MISSING -> R.string.bt_shizuku_missing
            Status.INCOMPATIBLE -> R.string.bt_shizuku_incompatible
            Status.DENIED -> if (requestFailed) R.string.bt_shizuku_request_failed else R.string.bt_shizuku_denied
            Status.READY -> R.string.bt_shizuku_ready
            Status.FAILED -> R.string.bt_shizuku_failed
        })
        findViewById<Button>(R.id.bt_shizuku_permission).apply {
            visibility = if (status == Status.READY) View.GONE else View.VISIBLE
            isEnabled = Link.provider == null && status == Status.DENIED
        }
    }

    private fun stopObservingShizuku() {
        shizukuObserver?.close()
        shizukuObserver = null
    }

    override fun onResume() {
        super.onResume()
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        stopObservingShizuku()
        dns.dismiss()
        super.onPause()
    }

    private companion object {
        const val REQUEST_SHIZUKU = 100
    }
}
