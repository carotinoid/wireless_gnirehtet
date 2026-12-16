package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView

class SettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, choices) }
    private var appNetwork: CheckBox? = null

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
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) {
            findViewById<View>(R.id.bt_app_settings).visibility = View.VISIBLE
            appNetwork = findViewById<CheckBox>(R.id.bt_app_network).apply {
                setOnClickListener {
                    if (Link.provider == null) choices.edit().putBoolean("bt_app_network", isChecked).apply()
                    else isChecked = companionEnabled()
                }
            }
        }
    }

    private fun render() {
        val idle = Link.provider == null
        if (!idle) dns.dismiss()
        findViewById<TextView>(R.id.dns_summary).text = dns.summary() ?: getString(R.string.dns_needs_edit)
        findViewById<TextView>(R.id.dns_note).setText(if (idle) R.string.dns_idle else R.string.dns_locked)
        findViewById<Button>(R.id.dns_edit).isEnabled = idle
        appNetwork?.let {
            it.isChecked = companionEnabled()
            it.isEnabled = idle
            findViewById<View>(R.id.bt_app_locked).visibility = if (idle) View.GONE else View.VISIBLE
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
