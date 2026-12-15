package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlin.concurrent.thread

class ConnectionLogActivity : WgniActivity() {
    private val history by lazy { ConnectionLog(this) }
    private val format by lazy { LogText(this) }
    private val list by lazy { findViewById<ListView>(R.id.log_entries) }
    private val tabs by lazy { findViewById<RadioGroup>(R.id.log_tabs) }
    private val clear by lazy { findViewById<Button>(R.id.clear_log) }
    private val export by lazy { findViewById<Button>(R.id.export_log) }
    private val check by lazy { findViewById<Button>(R.id.check_internet) }
    private val rows by lazy { LogAdapter() }
    private var subscription: AutoCloseable? = null
    private var dialog: AlertDialog? = null
    private var report: ((ProbeResult, Long) -> Unit)? = null
    private val internet by lazy { InternetCheck(this, check) { result, ms -> report?.invoke(result, ms) } }
    private val live = Runnable { renderLive() }
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        history.recoverInterrupted()
        showScreen(R.layout.connection_log)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        val config = resources.configuration
        if (config.screenHeightDp < 480 || config.fontScale > 1.35f) {
            text(R.id.log_info).visibility = View.GONE
        } else text(R.id.log_info).text = getString(R.string.log_info, ConnectionLog.LIMIT)
        list.emptyView = findViewById(R.id.log_empty)
        list.adapter = rows
        list.setOnItemClickListener { _, _, position, _ -> showDetails(rows.getItem(position)) }
        tabs.setOnCheckedChangeListener { _, _ -> selectTab() }
        check.setOnClickListener { Link.provider?.let { internet.start(it) } }
        export.setOnClickListener { exportLog() }
        clear.setOnClickListener {
            dialog = AlertDialog.Builder(this)
                .setTitle(R.string.log_clear_title)
                .setMessage(R.string.log_clear_hint)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.log_clear) { _, _ -> history.clear() }
                .show()
        }
    }

    private fun showDetails(entry: ConnectionLog.Entry) {
        dialog = AlertDialog.Builder(this)
            .setTitle(format.title(entry))
            .setMessage(format.details(entry))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun exportLog() {
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "WGNI-${System.currentTimeMillis()}.txt")
            }, SAVE)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.log_save_error, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SAVE || result != RESULT_OK) return
        val uri = data?.data ?: return
        val entries = history.entries()
        val app = applicationContext
        val labels = LogText(AppLanguage.localized(app))
        thread(name = "WGNI log export") {
            val saved = runCatching {
                val output = requireNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                output.bufferedWriter().use { it.write(labels.export(entries)) }
            }.isSuccess
            runOnUiThread {
                Toast.makeText(app, if (saved) R.string.log_saved else R.string.log_save_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        subscription = history.observe(::refresh)
        refresh()
    }

    override fun onStop() {
        subscription?.close()
        subscription = null
        tabs.removeCallbacks(live)
        internet.cancel()
        dialog?.dismiss()
        dialog = null
        super.onStop()
    }

    private fun refresh() {
        val atTop = !list.canScrollVertically(-1)
        rows.items = history.entries()
        rows.notifyDataSetChanged()
        if (atTop && rows.count > 0) list.setSelection(0)
        clear.isEnabled = rows.count > 0
        clear.visibility = if (clear.isEnabled) View.VISIBLE else View.GONE
        export.visibility = clear.visibility
        selectTab()
    }

    private fun selectTab() {
        val diagnostic = tabs.checkedRadioButtonId == R.id.diagnostics_tab
        findViewById<View>(R.id.log_history).visibility = if (diagnostic) View.GONE else View.VISIBLE
        findViewById<View>(R.id.log_diagnostics).visibility = if (diagnostic) View.VISIBLE else View.GONE
        tabs.removeCallbacks(live)
        if (!diagnostic || subscription == null) {
            internet.cancel()
            return
        }
        val issue = rows.items.firstOrNull(format::isIssue)
        text(R.id.issue_title).apply {
            text = issue?.let(format::issueTitle) ?: getString(R.string.log_no_issue)
            setTextColor(getColor(issue?.event?.color ?: R.color.secondary))
        }
        text(R.id.issue_details).showText(issue?.let {
            listOfNotNull("${format.time(it)}  ·  ${format.metadata(it)}", format.code(it),
                format.reason(it), format.hint(it)).joinToString("\n")
        })
        findViewById<Button>(R.id.show_issue).apply {
            visibility = if (issue == null) View.GONE else View.VISIBLE
            setOnClickListener { issue?.let(::showDetails) }
        }
        // A result from a previous connection does not describe the current one.
        val probe = rows.items.asSequence().takeWhile {
            !it.event.terminal && it.event != LogEvent.CONNECTED && it.event != LogEvent.RECOVERED &&
                it.event != LogEvent.SWITCHING && it.event != LogEvent.SWITCHED
        }.firstOrNull { it.snapshot?.probe != null }
        text(R.id.probe_result).showText(probe?.let { "${format.time(it)}  ·  ${format.reason(it)}" })
        renderLive()
    }

    private fun renderLive() {
        val host = Link.provider
        if (report !== Link.reportProbe) internet.cancel()
        report = Link.reportProbe
        check.visibility = if (report != null && host != null) View.VISIBLE else View.GONE
        text(R.id.live_state).setText(if (host == null) R.string.log_inactive else Link.message)
        val snapshot = if (host != null) Link.inspect?.invoke() else null
        text(R.id.live_summary).showText(snapshot?.let(format::overview)?.ifEmpty { null })
        val info = buildList {
            if (host != null) {
                snapshot?.let { add(format.readings(it, host, live = true)) }
                Link.diagnostic?.let { add(it) }
                if (Link.recoveries > 0) {
                    add(getString(R.string.link_recoveries, Link.recoveries))
                    Link.recoveryReason?.let { add(getString(R.string.link_last_issue, it)) }
                }
            }
        }
        findViewById<View>(R.id.live_details).visibility = if (info.isEmpty()) View.GONE else View.VISIBLE
        text(R.id.live_readings).showText(info.joinToString("\n").ifEmpty { null })
        if (host != null) tabs.postDelayed(live, 1000)
    }

    private inner class LogAdapter : BaseAdapter() {
        var items: List<ConnectionLog.Entry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.log_entry, parent, false)
            val entry = getItem(position)
            view.findViewById<TextView>(R.id.log_event).apply {
                text = format.title(entry)
                compoundDrawableTintList = getColorStateList(entry.event.color)
            }
            view.findViewById<TextView>(R.id.log_time).text = format.time(entry)
            view.findViewById<TextView>(R.id.log_context).text = format.metadata(entry)
            view.findViewById<TextView>(R.id.log_reason).showText(format.reason(entry))
            view.findViewById<TextView>(R.id.log_fault).showText(format.code(entry))
            return view
        }
    }

    private fun TextView.showText(value: String?) {
        text = value
        visibility = if (value == null) View.GONE else View.VISIBLE
    }

    private companion object { const val SAVE = 1 }
}
