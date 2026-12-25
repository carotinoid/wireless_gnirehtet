package io.github.carotinoid.wgni

import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.ScrollView
import java.util.Locale

internal class TimerControls(
    private val activity: Activity,
    private val codes: () -> FixedCodes,
    refresh: () -> Unit
) {
    private val controls = activity.findViewById<View>(R.id.timer_controls)
    private val managed = activity.findViewById<CheckBox>(R.id.timer_managed)
    private val fields = activity.findViewById<View>(R.id.timer_fields)
    private val setup = activity.findViewById<View>(R.id.timer_setup_fields)
    private val pin = activity.findViewById<EditText>(R.id.timer_pin)
    private val forget = activity.findViewById<Button>(R.id.timer_forget)
    private val enabled = activity.findViewById<CheckBox>(R.id.timer_enabled)
    private val duration = activity.findViewById<View>(R.id.timer_duration_fields)
    private val minutes = activity.findViewById<EditText>(R.id.timer_minutes)
    private val status = activity.findViewById<TextView>(R.id.timer_status)
    private val actions = activity.findViewById<View>(R.id.timer_actions)
    private val apply = activity.findViewById<Button>(R.id.timer_apply)
    private val disable = activity.findViewById<Button>(R.id.timer_disable)
    private val presets = mapOf(R.id.quick_15 to 15, R.id.quick_30 to 30, R.id.quick_60 to 60)
        .mapKeys { activity.findViewById<Button>(it.key) }
    private var dialog: AlertDialog? = null
    val selected get() = managed.isChecked

    init {
        for ((button, value) in presets) {
            button.text = activity.getString(R.string.quick_minutes, value)
            button.setOnClickListener {
                minutes.setText(String.format(Locale.ROOT, "%d", value))
                minutes.setSelection(minutes.length())
                minutes.error = null
            }
        }
        minutes.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val value = s.toString().toIntOrNull()
                for ((button, duration) in presets) button.isSelected = value == duration
            }
        })
        managed.isChecked = Link.changeTimer != null || Link.message == R.string.timer_starting
        managed.setOnCheckedChangeListener { _, _ -> refresh() }
        managed.setOnClickListener {
            if (selected) controls.post {
                if (Link.provider == null && selected) {
                    activity.findViewById<ScrollView>(R.id.options_scroll).smoothScrollTo(0, controls.top)
                }
            }
        }
        enabled.setOnCheckedChangeListener { _, _ -> if (Link.provider == null) refresh() }
        forget.setOnClickListener {
            try {
                codes().forgetPin()
                clearPin()
                refresh()
            } catch (_: Exception) {
                pin.error = activity.getString(R.string.timer_pin_error)
            }
        }
        apply.setOnClickListener {
            val value = readMinutes() ?: return@setOnClickListener
            if (alarmAllowed()) Link.changeTimer?.invoke(value)
        }
        disable.setOnClickListener {
            minutes.error = null
            Link.changeTimer?.invoke(0)
        }
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun render(available: Boolean, running: Boolean) {
        val live = available && running && Link.changeTimer != null
        val configuring = available && !running && selected
        controls.show(available && (!running || live))
        managed.show(!running)
        fields.show(configuring || live)
        setup.show(configuring)
        if (configuring) {
            val saved = codes().hasPin()
            pin.setHint(if (saved) R.string.timer_pin_saved else R.string.timer_pin_hint)
            forget.show(saved)
        } else clearPin()
        if (!live && !configuring) dismiss()
        duration.show(live || enabled.isChecked)
        status.show(live)
        actions.show(live)
        val timed = Link.deadlineMs != null
        if (live) enabled.isChecked = timed
        status.setText(when {
            Link.timerPending -> R.string.timer_updating
            timed -> R.string.timer_edit_hint
            else -> R.string.timer_off
        })
        apply.setText(if (timed) R.string.timer_apply else R.string.timer_start)
        disable.show(timed)
        for (view in listOf(minutes, apply, disable) + presets.keys) view.isEnabled = !Link.timerPending
    }

    fun clearPin() {
        pin.text.clear()
        pin.error = null
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    private fun readMinutes(): Int? {
        val value = minutes.text.toString().toIntOrNull()
        if (value == null || value !in 1..ShareTimer.MAX_MINUTES) {
            minutes.requestFocus()
            minutes.error = activity.getString(R.string.timer_duration_invalid)
            return null
        }
        return value
    }

    fun prepare(intent: Intent): Boolean {
        val value = if (enabled.isChecked) readMinutes() ?: return false else 0
        val digits = pin.text.toString()
        val useSaved = digits.isEmpty() && codes().hasPin()
        if (!useSaved && !codes().validPin(digits)) {
            pin.requestFocus()
            pin.error = activity.getString(R.string.timer_pin_invalid)
            return false
        }
        if (value > 0 && !alarmAllowed()) return false
        try {
            if (!useSaved) codes().savePin(digits)
        } catch (_: Exception) {
            pin.error = activity.getString(R.string.timer_pin_error)
            return false
        }
        intent.putExtra(ShareTimer.MINUTES, value)
        return true
    }

    private fun alarmAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 31 ||
            activity.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true) return true
        val settings = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${activity.packageName}"))
        dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.timer_label)
            .setMessage(R.string.timer_alarm_reason)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.timer_alarm_settings) { _, _ ->
                try {
                    activity.startActivity(settings)
                } catch (_: RuntimeException) {
                    minutes.error = activity.getString(R.string.timer_alarm_unavailable)
                }
            }.show()
        return false
    }
}
