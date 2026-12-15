package io.github.gys0821.wgni

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView

class SettingsActivity : WgniActivity() {
    private val dns by lazy { DnsDialog(this, getSharedPreferences("choices", MODE_PRIVATE)) }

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
    }

    private fun render() {
        val idle = Link.provider == null
        if (!idle) dns.dismiss()
        findViewById<TextView>(R.id.dns_summary).text = dns.summary() ?: getString(R.string.dns_needs_edit)
        findViewById<TextView>(R.id.dns_note).setText(if (idle) R.string.dns_idle else R.string.dns_locked)
        findViewById<Button>(R.id.dns_edit).isEnabled = idle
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
