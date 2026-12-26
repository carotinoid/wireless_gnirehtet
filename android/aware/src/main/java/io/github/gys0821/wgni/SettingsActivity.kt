package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView

class SettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, choices) }
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private val receiverModes = mapOf(
        R.id.bt_receiver_off to AppNetworkMode.OFF,
        R.id.bt_receiver_aware to AppNetworkMode.AWARE
    )
    private val channelModes = mapOf(
        R.id.aware_channel_auto to AwareChannel.AUTO,
        R.id.aware_channel_prefer_5 to AwareChannel.PREFER_5GHZ,
        R.id.aware_channel_force_5 to AwareChannel.FORCE_5GHZ,
        R.id.aware_channel_prefer_24 to AwareChannel.PREFER_24GHZ,
        R.id.aware_channel_force_24 to AwareChannel.FORCE_24GHZ
    )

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
            findViewById<View>(R.id.aware_channel_section).visibility = View.VISIBLE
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
        for ((id, mode) in channelModes) {
            findViewById<View>(id).setOnClickListener {
                if (Link.provider == null && it.isEnabled) {
                    choices.edit().putString(AWARE_CHANNEL, mode.name).apply()
                }
                render()
            }
        }
        for ((id, mode) in receiverModes) {
            findViewById<View>(id).setOnClickListener {
                if (Link.provider == null && it.isEnabled) {
                    choices.edit().putString("bt_receiver_network", mode.name).apply()
                }
                render()
            }
        }
    }

    private fun render() {
        val idle = Link.provider == null
        if (!idle) dns.dismiss()
        findViewById<TextView>(R.id.dns_summary).text = dns.summary() ?: getString(R.string.dns_needs_edit)
        findViewById<TextView>(R.id.dns_note).setText(if (idle) R.string.dns_idle else R.string.dns_locked)
        findViewById<Button>(R.id.dns_edit).isEnabled = idle
        val channelSupported = awareChannelSupported()
        findViewById<View>(R.id.aware_channel_locked).visibility = if (idle) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.aware_channel_status).setText(when {
            Build.VERSION.SDK_INT < 33 -> R.string.aware_channel_api_required
            channelSupported -> R.string.aware_channel_supported
            else -> R.string.aware_channel_unsupported
        })
        val canSelectChannel = Build.VERSION.SDK_INT >= 33 && aware
        val selectedChannel = awareChannel()
        val channelGroup = findViewById<RadioGroup>(R.id.aware_channel_group)
        for ((id, mode) in channelModes) {
            channelGroup.findViewById<View>(id).isEnabled = idle && (mode == AwareChannel.AUTO || canSelectChannel)
            if (mode == selectedChannel) channelGroup.check(id)
        }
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
    }

    override fun onResume() {
        super.onResume()
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        dns.dismiss()
        super.onPause()
    }
}
