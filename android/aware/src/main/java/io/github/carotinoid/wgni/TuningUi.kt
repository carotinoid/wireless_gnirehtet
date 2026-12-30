package io.github.carotinoid.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

internal class TuningUi(
    private val activity: Activity,
    private val choices: SharedPreferences
) {
    private val groups = mutableListOf<Group>()
    private val valueControls = mutableListOf<View>()
    private val updaters = mutableListOf<() -> Unit>()
    private var cachedA: ProviderTuning? = null
    private var cachedB: ReceiverTuning? = null
    private var cachedS: SyncTuning? = null
    private var dialog: AlertDialog? = null
    private var editDialog: AlertDialog? = null

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private class Group(
        val titleView: TextView,
        val summaryView: TextView,
        val body: View,
        val titleText: String,
        val badgeText: String?,
        var expanded: Boolean,
        val modifiedCount: () -> Int
    )

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
        editDialog?.dismiss()
        editDialog = null
    }

    fun dismissEditors() {
        editDialog?.dismiss()
        editDialog = null
    }

    fun showHelp(titleRes: Int, helpRes: Int) {
        dismiss()
        val shown = AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setMessage(helpRes)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog = shown
        shown.setOnDismissListener { if (dialog === shown) dialog = null }
        shown.show()
    }

    fun attachGroup(
        headerId: Int,
        titleId: Int,
        summaryId: Int,
        bodyId: Int,
        titleRes: Int,
        badgeRes: Int? = null,
        expandedInitially: Boolean = false,
        modifiedCount: () -> Int = { 0 }
    ): LinearLayout {
        val header = activity.findViewById<View>(headerId)
        val titleView = activity.findViewById<TextView>(titleId)
        val summaryView = activity.findViewById<TextView>(summaryId)
        val body = activity.findViewById<LinearLayout>(bodyId)
        val titleText = activity.getString(titleRes)
        val badgeText = badgeRes?.let { activity.getString(it) }
        val group = Group(titleView, summaryView, body, titleText, badgeText, expandedInitially, modifiedCount)
        groups.add(group)
        header.contentDescription = activity.getString(R.string.tune_group_toggle_cd, titleText)
        header.setOnClickListener {
            group.expanded = !group.expanded
            renderGroup(group)
        }
        renderGroup(group)
        return body
    }

    private fun renderGroup(group: Group) {
        val arrow = if (group.expanded) "▾" else "▸"
        group.titleView.text = "$arrow ${group.titleText}"
        val mod = group.modifiedCount()
        val parts = buildList {
            group.badgeText?.let { add(it) }
            if (mod > 0) add(activity.getString(R.string.tune_group_modified, mod))
        }
        group.summaryView.text = parts.joinToString(" · ")
        group.summaryView.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        group.body.visibility = if (group.expanded) View.VISIBLE else View.GONE
    }

    private fun helpButton(titleRes: Int, helpRes: Int, tag: String): Button {
        val title = activity.getString(titleRes)
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
            marginStart = dp(8)
        }
        btn.minimumHeight = dp(40)
        btn.setPadding(0, 0, 0, 0)
        btn.text = activity.getString(R.string.tune_help_button)
        btn.contentDescription = activity.getString(R.string.tune_help_cd, title)
        btn.tag = "help_$tag"
        btn.setOnClickListener { showHelp(titleRes, helpRes) }
        return btn
    }

    private fun rowContainer(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(8)
        }
    }

    fun addToggleRow(
        container: LinearLayout,
        tag: String,
        titleRes: Int,
        helpRes: Int,
        read: () -> Boolean,
        write: (Boolean) -> Unit
    ) {
        val row = rowContainer()
        val check = CheckBox(activity, null, 0, R.style.Option)
        check.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        check.isSaveEnabled = false
        check.text = activity.getString(titleRes)
        check.tag = tag
        check.setOnClickListener {
            if (Link.provider == null) {
                write(check.isChecked)
                render(idle = true)
            } else {
                check.isChecked = read()
            }
        }
        row.addView(check)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(check)
        updaters.add { check.isChecked = read() }
    }

    fun <T> addChoiceRow(
        container: LinearLayout,
        tag: String,
        titleRes: Int,
        helpRes: Int,
        options: List<Pair<T, Int>>,
        defaultValue: T,
        read: () -> T,
        write: (T) -> Unit
    ) {
        val row = rowContainer()
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        btn.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        btn.tag = tag
        btn.setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val current = read()
            val labels = options.map { activity.getString(it.second) }.toTypedArray()
            val checked = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
            dismissEditors()
            val shown = AlertDialog.Builder(activity)
                .setTitle(titleRes)
                .setSingleChoiceItems(labels, checked) { dlg, which ->
                    if (Link.provider == null) {
                        write(options[which].first)
                        render(idle = true)
                    }
                    dlg.dismiss()
                }
                .setNeutralButton(R.string.tune_reset_default) { _, _ ->
                    if (Link.provider == null) {
                        write(defaultValue)
                        render(idle = true)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            editDialog = shown
            shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
            shown.show()
        }
        row.addView(btn)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(btn)
        updaters.add {
            val value = read()
            val label = options.firstOrNull { it.first == value }?.second?.let(activity::getString).orEmpty()
            btn.text = "${activity.getString(titleRes)}\n$label"
        }
    }

    fun addIntRow(
        container: LinearLayout,
        tag: String,
        titleRes: Int,
        helpRes: Int,
        min: Int,
        max: Int,
        defaultValue: Int,
        format: (Int) -> String,
        read: () -> Int,
        write: (Int) -> Unit,
        extraValidator: ((Int) -> Boolean)? = null,
        maxProvider: () -> Int = { max },
        rangeTextProvider: ((Int, Int) -> String)? = null
    ) {
        val row = rowContainer()
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        btn.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        btn.tag = tag
        btn.setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val effectiveMax = maxProvider().coerceIn(min, max)
            val effectiveRange = rangeTextProvider?.invoke(min, effectiveMax) ?: "$min–$effectiveMax"
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(4))
            }
            val hint = TextView(activity).apply {
                text = "${activity.getString(R.string.tune_default_value, format(defaultValue))}\n" +
                    activity.getString(R.string.tune_range_hint, effectiveRange)
                textSize = 13f
                setTextColor(activity.getColor(R.color.secondary))
            }
            val input = EditText(activity, null, 0, R.style.Input).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(read().toString())
                setSelection(text.length)
            }
            box.addView(hint)
            box.addView(input)
            dismissEditors()
            val shown = AlertDialog.Builder(activity)
                .setTitle(titleRes)
                .setView(box)
                .setNeutralButton(R.string.tune_reset_default) { _, _ ->
                    if (Link.provider == null) {
                        write(defaultValue)
                        render(idle = true)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, null)
                .create()
            editDialog = shown
            shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
            shown.show()
            shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (Link.provider != null) return@setOnClickListener
                val parsed = input.text.toString().trim().toIntOrNull()
                val valid = parsed != null && parsed in min..effectiveMax && (extraValidator?.invoke(parsed) != false)
                if (!valid) {
                    input.error = if (extraValidator != null) {
                        activity.getString(R.string.tune_range_hint, effectiveRange)
                    } else {
                        activity.getString(R.string.tune_invalid_number, min, effectiveMax)
                    }
                    return@setOnClickListener
                }
                write(parsed!!)
                render(idle = true)
                shown.dismiss()
            }
        }
        row.addView(btn)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(btn)
        updaters.add {
            val value = read()
            btn.text = "${activity.getString(titleRes)}\n${format(value)}"
        }
    }

    fun addTenthsMsRow(
        container: LinearLayout,
        tag: String,
        titleRes: Int,
        helpRes: Int,
        minTenths: Int,
        maxTenths: Int,
        defaultTenths: Int,
        read: () -> Int,
        write: (Int) -> Unit
    ) {
        fun fmt(tenths: Int): String = if (tenths <= 0) {
            activity.getString(R.string.tune_immediate)
        } else {
            val text = String.format(Locale.US, "%.1f", tenths / 10.0)
            activity.getString(R.string.tune_unit_tenths_ms, text)
        }

        val row = rowContainer()
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        btn.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        btn.tag = tag
        btn.setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(4))
            }
            val minLabel = String.format(Locale.US, "%.1f", minTenths / 10.0)
            val maxLabel = String.format(Locale.US, "%.1f", maxTenths / 10.0)
            val hint = TextView(activity).apply {
                text = "${activity.getString(R.string.tune_default_value, fmt(defaultTenths))}\n" +
                    activity.getString(R.string.tune_range_hint, "$minLabel–$maxLabel ms")
                textSize = 13f
                setTextColor(activity.getColor(R.color.secondary))
            }
            val input = EditText(activity, null, 0, R.style.Input).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(String.format(Locale.US, "%.1f", read() / 10.0))
                setSelection(text.length)
            }
            box.addView(hint)
            box.addView(input)
            dismissEditors()
            val shown = AlertDialog.Builder(activity)
                .setTitle(titleRes)
                .setView(box)
                .setNeutralButton(R.string.tune_reset_default) { _, _ ->
                    if (Link.provider == null) {
                        write(defaultTenths)
                        render(idle = true)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, null)
                .create()
            editDialog = shown
            shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
            shown.show()
            shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (Link.provider != null) return@setOnClickListener
                val raw = input.text.toString().trim().toDoubleOrNull()
                val tenths = if (raw != null && raw.isFinite() && raw >= 0.0) {
                    kotlin.math.round(raw * 10.0).toInt()
                } else null
                if (tenths == null || tenths !in minTenths..maxTenths) {
                    input.error = activity.getString(R.string.tune_invalid_decimal, minLabel, maxLabel)
                    return@setOnClickListener
                }
                write(tenths)
                render(idle = true)
                shown.dismiss()
            }
        }
        row.addView(btn)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(btn)
        updaters.add {
            btn.text = "${activity.getString(titleRes)}\n${fmt(read())}"
        }
    }

    fun addPresetRow(
        container: LinearLayout,
        tag: String,
        transport: PresetTransport,
        titleRes: Int,
        helpRes: Int
    ) {
        val presets = TuningPresets.forTransport(transport)
        val row = rowContainer()
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        btn.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        btn.tag = tag
        btn.setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val current = SyncTuning.load(choices)
            val matched = TuningPresets.match(transport, current)
            var selected = matched ?: presets.first()

            val scroll = ScrollView(activity)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(8))
            }
            val radioGroup = RadioGroup(activity).apply {
                orientation = LinearLayout.VERTICAL
                isSaveEnabled = false
            }
            val detail = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
                setBackgroundResource(R.drawable.panel)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                textSize = 13f
                setTextColor(activity.getColor(R.color.secondary))
                this.tag = "preset_detail"
            }

            val idToPreset = mutableMapOf<Int, TuningPreset>()
            presets.forEachIndexed { idx, preset ->
                val radio = RadioButton(activity, null, 0, R.style.Option).apply {
                    id = View.generateViewId()
                    isSaveEnabled = false
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = dp(8)
                    }
                    text = "${activity.getString(preset.titleRes)}\n${activity.getString(preset.summaryRes)}"
                    this.tag = "preset_option_${preset.id}"
                }
                idToPreset[radio.id] = preset
                radioGroup.addView(radio)
                if (preset.id == selected.id) radioGroup.check(radio.id)
            }
            detail.text = activity.getString(selected.detailRes)
            radioGroup.setOnCheckedChangeListener { _, checkedId ->
                val picked = idToPreset[checkedId] ?: return@setOnCheckedChangeListener
                selected = picked
                detail.text = activity.getString(picked.detailRes)
            }

            box.addView(radioGroup)
            box.addView(detail)
            scroll.addView(box)

            dismissEditors()
            val shown = AlertDialog.Builder(activity)
                .setTitle(titleRes)
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.tune_preset_apply) { _, _ ->
                    if (Link.provider == null) {
                        val updated = selected.applyTo(SyncTuning.load(choices))
                        updated.save(choices)
                        render(idle = true)
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.tune_preset_applied, activity.getString(selected.titleRes)),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .create()
            editDialog = shown
            shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
            shown.show()
        }
        row.addView(btn)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(btn)
        updaters.add {
            val matched = TuningPresets.match(transport, cachedS ?: SyncTuning.load(choices))
            val label = matched?.titleRes?.let(activity::getString)
                ?: activity.getString(R.string.tune_preset_custom)
            btn.text = "${activity.getString(titleRes)}\n$label"
        }
    }

    private class AppEntry(val packageName: String, val label: String)

    fun addVpnAppsRow(
        container: LinearLayout,
        tag: String,
        titleRes: Int,
        helpRes: Int,
        read: () -> Set<String>,
        write: (Set<String>) -> Unit
    ) {
        val row = rowContainer()
        val btn = Button(activity, null, 0, R.style.Control)
        btn.layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        btn.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        btn.tag = tag
        btn.setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val pm = activity.packageManager
            val initial = read()
            val selected = LinkedHashSet(initial)
            val discovered = LinkedHashMap<String, AppEntry>()
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (info in pm.queryIntentActivities(query, 0)) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == activity.packageName || pkg in discovered) continue
                val label = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: pkg
                discovered[pkg] = AppEntry(pkg, label)
            }
            for (pkg in initial) {
                if (pkg == activity.packageName || pkg in discovered) continue
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
                discovered[pkg] = AppEntry(pkg, label)
            }
            val apps = discovered.values.sortedWith(
                compareByDescending<AppEntry> { it.packageName in initial }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
                    .thenBy { it.packageName }
            )

            val rootBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(4))
            }
            val search = EditText(activity, null, 0, R.style.Input).apply {
                hint = activity.getString(R.string.tune_vpn_apps_search)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
                this.tag = "vpn_apps_search"
            }
            val scroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f).apply {
                    topMargin = dp(8)
                }
            }
            val listBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                this.tag = "vpn_apps_list"
            }
            val emptyView = TextView(activity).apply {
                text = activity.getString(R.string.tune_vpn_apps_empty)
                textSize = 13f
                setTextColor(activity.getColor(R.color.secondary))
                setPadding(0, dp(10), 0, dp(10))
                this.tag = "vpn_apps_empty"
            }
            val checkBoxes = mutableListOf<Pair<AppEntry, CheckBox>>()
            for (entry in apps) {
                val cb = CheckBox(activity, null, 0, R.style.Option).apply {
                    isSaveEnabled = false
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    }
                    text = if (entry.label == entry.packageName) entry.packageName
                    else "${entry.label}\n${entry.packageName}"
                    isChecked = entry.packageName in selected
                    this.tag = "vpn_app_${entry.packageName}"
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(entry.packageName)
                        else selected.remove(entry.packageName)
                    }
                }
                checkBoxes.add(entry to cb)
                listBox.addView(cb)
            }
            listBox.addView(emptyView)
            fun applyFilter(raw: String) {
                val q = raw.trim().lowercase(Locale.ROOT)
                var visible = 0
                for ((entry, cb) in checkBoxes) {
                    val match = q.isEmpty() ||
                        entry.label.lowercase(Locale.ROOT).contains(q) ||
                        entry.packageName.lowercase(Locale.ROOT).contains(q)
                    cb.visibility = if (match) View.VISIBLE else View.GONE
                    if (match) visible++
                }
                emptyView.visibility = if (visible == 0) View.VISIBLE else View.GONE
            }
            applyFilter("")
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = applyFilter(s?.toString().orEmpty())
            })
            scroll.addView(listBox)
            rootBox.addView(search)
            rootBox.addView(scroll)

            dismissEditors()
            val shown = AlertDialog.Builder(activity)
                .setTitle(R.string.tune_vpn_apps_dialog_title)
                .setView(rootBox)
                .setNeutralButton(R.string.tune_vpn_apps_all) { _, _ ->
                    if (Link.provider == null) {
                        write(emptySet())
                        render(idle = true)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save) { _, _ ->
                    if (Link.provider == null) {
                        write(LinkedHashSet(selected))
                        render(idle = true)
                    }
                }
                .create()
            editDialog = shown
            shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
            shown.show()
        }
        row.addView(btn)
        row.addView(helpButton(titleRes, helpRes, tag))
        container.addView(row)
        valueControls.add(btn)
        updaters.add {
            val current = read()
            val summary = if (current.isEmpty()) activity.getString(R.string.tune_vpn_apps_all_summary)
            else activity.getString(R.string.tune_vpn_apps_count, current.size)
            btn.text = "${activity.getString(titleRes)}\n$summary"
        }
    }

    fun confirmReset(titleRes: Int, messageRes: Int, action: () -> Unit) {
        if (Link.provider != null) return
        dismissEditors()
        val shown = AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.tune_reset_default) { _, _ ->
                if (Link.provider == null) {
                    action()
                    render(idle = true)
                    Toast.makeText(activity, R.string.tune_reset_done, Toast.LENGTH_SHORT).show()
                }
            }
            .create()
        editDialog = shown
        shown.setOnDismissListener { if (editDialog === shown) editDialog = null }
        shown.show()
    }

    fun render(idle: Boolean) {
        if (!idle) dismissEditors()
        cachedA = ProviderTuning.load(choices)
        cachedB = ReceiverTuning.load(choices)
        cachedS = SyncTuning.load(choices)
        try {
            updaters.forEach { it() }
            valueControls.forEach { it.isEnabled = idle }
            groups.forEach(::renderGroup)
        } finally {
            cachedA = null
            cachedB = null
            cachedS = null
        }
    }

    fun buildAll() {
        fun sec(v: Int) = activity.getString(R.string.tune_unit_sec, v)
        fun ms(v: Int) = activity.getString(R.string.tune_unit_ms, v)
        fun bytes(v: Int) = activity.getString(R.string.tune_unit_bytes, v)
        fun kb(v: Int) = activity.getString(R.string.tune_unit_kb, v)
        fun count(v: Int) = activity.getString(R.string.tune_unit_count, v)
        fun splitBytes(v: Int) = if (v <= 0) activity.getString(R.string.tune_split_off_bytes) else bytes(v)

        fun a() = cachedA ?: ProviderTuning.load(choices)
        fun b() = cachedB ?: ReceiverTuning.load(choices)
        fun s() = cachedS ?: SyncTuning.load(choices)
        fun updateA(f: (ProviderTuning) -> ProviderTuning) = f(ProviderTuning.load(choices)).sanitized().save(choices)
        fun updateB(f: (ReceiverTuning) -> ReceiverTuning) = f(ReceiverTuning.load(choices)).sanitized().save(choices)
        fun updateS(f: (SyncTuning) -> SyncTuning) = f(SyncTuning.load(choices)).sanitized().save(choices)

        // Wire ? buttons on existing controls
        activity.findViewById<View>(R.id.help_bt_app_a).setOnClickListener {
            showHelp(R.string.bt_app_network, R.string.tune_help_bt_app_a)
        }
        activity.findViewById<View>(R.id.help_dns).setOnClickListener {
            showHelp(R.string.receiver_dns, R.string.tune_help_dns)
        }
        activity.findViewById<View>(R.id.help_bt_app_b).setOnClickListener {
            showHelp(R.string.bt_app_section, R.string.tune_help_bt_app_b)
        }

        // Group A1: Policy (expanded by default so existing bt_app_settings stays visible)
        attachGroup(
            R.id.group_a_policy_header, R.id.group_a_policy_title, R.id.group_a_policy_summary,
            R.id.group_a_policy_body, R.string.tune_group_a_policy, R.string.tune_badge_a,
            expandedInitially = true,
            modifiedCount = { if (!a().allowPeerTuning) 1 else 0 }
        )
        val rowsAPolicy = activity.findViewById<LinearLayout>(R.id.rows_a_policy)
        addToggleRow(rowsAPolicy, "a_allow_peer_tuning",
            R.string.tune_a_allow_peer_title, R.string.tune_a_allow_peer_help,
            { a().allowPeerTuning }, { v -> updateA { it.copy(allowPeerTuning = v) } })

        // Group A2: Discovery & Advertising
        val bodyADiscovery = attachGroup(
            R.id.group_a_discovery_header, R.id.group_a_discovery_title, R.id.group_a_discovery_summary,
            R.id.group_a_discovery_body, R.string.tune_group_a_discovery, R.string.tune_badge_a,
            expandedInitially = false,
            modifiedCount = {
                val t = a()
                var n = 0
                if (t.codedAdvertiseInterval != ProviderTuning.DEFAULT.codedAdvertiseInterval) n++
                if (t.codedTxPower != ProviderTuning.DEFAULT.codedTxPower) n++
                if (t.autoClassicBeaconDelaySec != ProviderTuning.DEFAULT.autoClassicBeaconDelaySec) n++
                if (t.providerSetupTimeoutSec != ProviderTuning.DEFAULT.providerSetupTimeoutSec) n++
                n
            }
        )
        addChoiceRow(bodyADiscovery, "a_coded_adv_interval",
            R.string.tune_a_adv_interval_title, R.string.tune_a_adv_interval_help,
            listOf(
                CodedAdvInterval.LOW to R.string.tune_a_adv_interval_low,
                CodedAdvInterval.MEDIUM to R.string.tune_a_adv_interval_medium,
                CodedAdvInterval.HIGH to R.string.tune_a_adv_interval_high
            ),
            ProviderTuning.DEFAULT.codedAdvertiseInterval,
            { a().codedAdvertiseInterval }, { v -> updateA { it.copy(codedAdvertiseInterval = v) } })
        addChoiceRow(bodyADiscovery, "a_coded_tx_power",
            R.string.tune_a_tx_power_title, R.string.tune_a_tx_power_help,
            listOf(
                CodedTxPower.HIGH to R.string.tune_a_tx_power_high,
                CodedTxPower.MEDIUM to R.string.tune_a_tx_power_medium,
                CodedTxPower.LOW to R.string.tune_a_tx_power_low
            ),
            ProviderTuning.DEFAULT.codedTxPower,
            { a().codedTxPower }, { v -> updateA { it.copy(codedTxPower = v) } })
        addIntRow(bodyADiscovery, "a_auto_classic_delay",
            R.string.tune_a_classic_delay_title, R.string.tune_a_classic_delay_help,
            0, 30, ProviderTuning.DEFAULT.autoClassicBeaconDelaySec, ::sec,
            { a().autoClassicBeaconDelaySec }, { v -> updateA { it.copy(autoClassicBeaconDelaySec = v) } })
        addIntRow(bodyADiscovery, "a_setup_timeout",
            R.string.tune_a_setup_timeout_title, R.string.tune_a_setup_timeout_help,
            30, 300, ProviderTuning.DEFAULT.providerSetupTimeoutSec, ::sec,
            { a().providerSetupTimeoutSec }, { v -> updateA { it.copy(providerSetupTimeoutSec = v) } })

        // Group B0: Presets by transport (expanded by default)
        val bodyBPresets = attachGroup(
            R.id.group_b_presets_header, R.id.group_b_presets_title, R.id.group_b_presets_summary,
            R.id.group_b_presets_body, R.string.tune_group_b_presets, R.string.tune_badge_sync,
            expandedInitially = true,
            modifiedCount = { TuningPresets.nonDefaultTransportCount(s()) }
        )
        addPresetRow(bodyBPresets, "preset_aware", PresetTransport.AWARE,
            R.string.tune_preset_aware_row, R.string.tune_preset_aware_help)
        addPresetRow(bodyBPresets, "preset_classic", PresetTransport.CLASSIC,
            R.string.tune_preset_classic_row, R.string.tune_preset_classic_help)
        addPresetRow(bodyBPresets, "preset_coded", PresetTransport.CODED,
            R.string.tune_preset_coded_row, R.string.tune_preset_coded_help)

        // Group B1: DNS & App Connectivity (expanded by default)
        attachGroup(
            R.id.group_b_network_header, R.id.group_b_network_title, R.id.group_b_network_summary,
            R.id.group_b_network_body, R.string.tune_group_b_network, R.string.tune_badge_b,
            expandedInitially = true,
            modifiedCount = {
                val t = b()
                listOf(t.vpnAllowedApps.isNotEmpty(), t.blockQuic).count { it }
            }
        )
        val rowsBNetwork = activity.findViewById<LinearLayout>(R.id.rows_b_network)
        addVpnAppsRow(rowsBNetwork, "b_vpn_apps",
            R.string.tune_b_vpn_apps_title, R.string.tune_b_vpn_apps_help,
            { b().vpnAllowedApps }, { v -> updateB { it.copy(vpnAllowedApps = v) } })
        addToggleRow(rowsBNetwork, "b_block_quic",
            R.string.tune_b_block_quic_title, R.string.tune_b_block_quic_help,
            { b().blockQuic }, { v -> updateB { it.copy(blockQuic = v) } })

        // Group B2: VPN MTU
        val bodyBMtu = attachGroup(
            R.id.group_b_mtu_header, R.id.group_b_mtu_title, R.id.group_b_mtu_summary,
            R.id.group_b_mtu_body, R.string.tune_group_b_mtu, R.string.tune_badge_sync,
            expandedInitially = false,
            modifiedCount = { if (b().vpnMtu != ReceiverTuning.DEFAULT.vpnMtu) 1 else 0 }
        )
        addIntRow(bodyBMtu, "b_vpn_mtu",
            R.string.tune_b_vpn_mtu_title, R.string.tune_b_vpn_mtu_help,
            576, 1500, ReceiverTuning.DEFAULT.vpnMtu, ::bytes,
            { b().vpnMtu }, { v -> updateB { it.copy(vpnMtu = v) } })

        // Group B3: Link & Heartbeat (Auto-synced to A)
        val bodyBLink = attachGroup(
            R.id.group_b_link_header, R.id.group_b_link_title, R.id.group_b_link_summary,
            R.id.group_b_link_body, R.string.tune_group_b_link, R.string.tune_badge_sync,
            expandedInitially = false,
            modifiedCount = {
                val t = s(); val d = SyncTuning.DEFAULT
                listOf(
                    t.heartbeatIdleSec != d.heartbeatIdleSec,
                    t.heartbeatResponseSec != d.heartbeatResponseSec,
                    t.codedHeartbeatResponseSec != d.codedHeartbeatResponseSec,
                    t.heartbeatMaxMisses != d.heartbeatMaxMisses,
                    t.codedHeartbeatMaxMisses != d.codedHeartbeatMaxMisses,
                    t.recoveryWindowSec != d.recoveryWindowSec,
                    t.writeStallSec != d.writeStallSec,
                    t.codedWriteStallSec != d.codedWriteStallSec
                ).count { it }
            }
        )
        addIntRow(bodyBLink, "b_hb_idle",
            R.string.tune_b_hb_idle_title, R.string.tune_b_hb_idle_help,
            5, 120, SyncTuning.DEFAULT.heartbeatIdleSec, ::sec,
            { s().heartbeatIdleSec }, { v -> updateS { it.copy(heartbeatIdleSec = v) } })
        addIntRow(bodyBLink, "b_hb_response",
            R.string.tune_b_hb_resp_title, R.string.tune_b_hb_resp_help,
            3, 60, SyncTuning.DEFAULT.heartbeatResponseSec, ::sec,
            { s().heartbeatResponseSec }, { v -> updateS { it.copy(heartbeatResponseSec = v) } })
        addIntRow(bodyBLink, "b_coded_hb_response",
            R.string.tune_b_coded_hb_resp_title, R.string.tune_b_coded_hb_resp_help,
            5, 60, SyncTuning.DEFAULT.codedHeartbeatResponseSec, ::sec,
            { s().codedHeartbeatResponseSec }, { v -> updateS { it.copy(codedHeartbeatResponseSec = v) } })
        addIntRow(bodyBLink, "b_hb_misses",
            R.string.tune_b_hb_misses_title, R.string.tune_b_hb_misses_help,
            1, 10, SyncTuning.DEFAULT.heartbeatMaxMisses, ::count,
            { s().heartbeatMaxMisses }, { v -> updateS { it.copy(heartbeatMaxMisses = v) } })
        addIntRow(bodyBLink, "b_coded_hb_misses",
            R.string.tune_b_coded_hb_misses_title, R.string.tune_b_coded_hb_misses_help,
            1, 10, SyncTuning.DEFAULT.codedHeartbeatMaxMisses, ::count,
            { s().codedHeartbeatMaxMisses }, { v -> updateS { it.copy(codedHeartbeatMaxMisses = v) } })
        addIntRow(bodyBLink, "b_recovery_window",
            R.string.tune_b_recovery_window_title, R.string.tune_b_recovery_window_help,
            30, 300, SyncTuning.DEFAULT.recoveryWindowSec, ::sec,
            { s().recoveryWindowSec }, { v -> updateS { it.copy(recoveryWindowSec = v) } })
        addIntRow(bodyBLink, "b_write_stall",
            R.string.tune_b_write_stall_title, R.string.tune_b_write_stall_help,
            2, 30, SyncTuning.DEFAULT.writeStallSec, ::sec,
            { s().writeStallSec }, { v -> updateS { it.copy(writeStallSec = v) } })
        addIntRow(bodyBLink, "b_coded_write_stall",
            R.string.tune_b_coded_write_stall_title, R.string.tune_b_coded_write_stall_help,
            3, 60, SyncTuning.DEFAULT.codedWriteStallSec, ::sec,
            { s().codedWriteStallSec }, { v -> updateS { it.copy(codedWriteStallSec = v) } })

        // Group B4: Bluetooth LE Long Range (Auto-synced to A)
        val bodyBCoded = attachGroup(
            R.id.group_b_coded_header, R.id.group_b_coded_title, R.id.group_b_coded_summary,
            R.id.group_b_coded_body, R.string.tune_group_b_coded, R.string.tune_badge_sync,
            expandedInitially = false,
            modifiedCount = {
                val t = s(); val d = SyncTuning.DEFAULT
                listOf(
                    t.codedPhy != d.codedPhy,
                    t.codedTcpSplitMode != d.codedTcpSplitMode,
                    t.codedTcpMaxBytes != d.codedTcpMaxBytes,
                    t.codedTcpMinBytes != d.codedTcpMinBytes,
                    t.codedTcpTrimBytes != d.codedTcpTrimBytes,
                    t.codedQueueMaxPackets != d.codedQueueMaxPackets,
                    t.codedQueueAdaptive != d.codedQueueAdaptive,
                    t.codedQueueMaxKb != d.codedQueueMaxKb,
                    t.codedQueueMinKb != d.codedQueueMinKb,
                    t.codedAckPriority != d.codedAckPriority,
                    t.codedAckGroupMax != d.codedAckGroupMax
                ).count { it }
            }
        )
        addChoiceRow(bodyBCoded, "b_coded_phy",
            R.string.tune_b_coded_phy_title, R.string.tune_b_coded_phy_help,
            listOf(8 to R.string.tune_b_coded_phy_s8, 2 to R.string.tune_b_coded_phy_s2),
            SyncTuning.DEFAULT.codedPhy,
            { s().codedPhy }, { v -> updateS { it.copy(codedPhy = v) } })
        addChoiceRow(bodyBCoded, "b_coded_split_mode",
            R.string.tune_b_coded_split_mode_title, R.string.tune_b_coded_split_mode_help,
            listOf(
                TcpSplitMode.ADAPTIVE to R.string.tune_b_coded_split_adaptive,
                TcpSplitMode.FIXED to R.string.tune_b_coded_split_fixed,
                TcpSplitMode.OFF to R.string.tune_b_coded_split_off
            ),
            SyncTuning.DEFAULT.codedTcpSplitMode,
            { s().codedTcpSplitMode }, { v -> updateS { it.copy(codedTcpSplitMode = v) } })
        addIntRow(bodyBCoded, "b_coded_tcp_max",
            R.string.tune_b_coded_tcp_max_title, R.string.tune_b_coded_tcp_max_help,
            512, 1500, SyncTuning.DEFAULT.codedTcpMaxBytes, ::bytes,
            { s().codedTcpMaxBytes }, { v -> updateS { it.copy(codedTcpMaxBytes = v) } })
        addIntRow(bodyBCoded, "b_coded_tcp_min",
            R.string.tune_b_coded_tcp_min_title, R.string.tune_b_coded_tcp_min_help,
            512, 1500, SyncTuning.DEFAULT.codedTcpMinBytes, ::bytes,
            { s().codedTcpMinBytes }, { v -> updateS { it.copy(codedTcpMinBytes = v) } },
            maxProvider = { s().codedTcpMaxBytes })
        addIntRow(bodyBCoded, "b_coded_tcp_trim",
            R.string.tune_b_coded_tcp_trim_title, R.string.tune_b_coded_tcp_trim_help,
            0, 64, SyncTuning.DEFAULT.codedTcpTrimBytes, ::bytes,
            { s().codedTcpTrimBytes }, { v -> updateS { it.copy(codedTcpTrimBytes = v) } })
        addIntRow(bodyBCoded, "b_coded_queue_packets",
            R.string.tune_b_coded_q_packets_title, R.string.tune_b_coded_q_packets_help,
            4, 128, SyncTuning.DEFAULT.codedQueueMaxPackets, ::count,
            { s().codedQueueMaxPackets }, { v -> updateS { it.copy(codedQueueMaxPackets = v) } })
        addToggleRow(bodyBCoded, "b_coded_queue_adaptive",
            R.string.tune_b_coded_q_adaptive_title, R.string.tune_b_coded_q_adaptive_help,
            { s().codedQueueAdaptive }, { v -> updateS { it.copy(codedQueueAdaptive = v) } })
        addIntRow(bodyBCoded, "b_coded_queue_max_kb",
            R.string.tune_b_coded_q_max_kb_title, R.string.tune_b_coded_q_max_kb_help,
            4, 128, SyncTuning.DEFAULT.codedQueueMaxKb, ::kb,
            { s().codedQueueMaxKb }, { v -> updateS { it.copy(codedQueueMaxKb = v) } })
        addIntRow(bodyBCoded, "b_coded_queue_min_kb",
            R.string.tune_b_coded_q_min_kb_title, R.string.tune_b_coded_q_min_kb_help,
            2, 64, SyncTuning.DEFAULT.codedQueueMinKb, ::kb,
            { s().codedQueueMinKb }, { v -> updateS { it.copy(codedQueueMinKb = v) } },
            maxProvider = { minOf(64, s().codedQueueMaxKb) })
        addToggleRow(bodyBCoded, "b_coded_ack_priority",
            R.string.tune_b_coded_ack_priority_title, R.string.tune_b_coded_ack_priority_help,
            { s().codedAckPriority }, { v -> updateS { it.copy(codedAckPriority = v) } })
        addIntRow(bodyBCoded, "b_coded_ack_group",
            R.string.tune_b_coded_ack_group_title, R.string.tune_b_coded_ack_group_help,
            1, 16, SyncTuning.DEFAULT.codedAckGroupMax, ::count,
            { s().codedAckGroupMax }, { v -> updateS { it.copy(codedAckGroupMax = v) } })

        // Group B5: Bluetooth Classic & Common record (Auto-synced to A)
        val bodyBClassic = attachGroup(
            R.id.group_b_classic_header, R.id.group_b_classic_title, R.id.group_b_classic_summary,
            R.id.group_b_classic_body, R.string.tune_group_b_classic, R.string.tune_badge_sync,
            expandedInitially = false,
            modifiedCount = {
                val t = s(); val d = SyncTuning.DEFAULT
                listOf(
                    t.classicBatchBytes != d.classicBatchBytes,
                    t.classicCoalesceTenthsMs != d.classicCoalesceTenthsMs,
                    t.classicAckGroupMax != d.classicAckGroupMax,
                    t.btMaxRecordBytes != d.btMaxRecordBytes
                ).count { it }
            }
        )
        addIntRow(bodyBClassic, "b_classic_batch",
            R.string.tune_b_classic_batch_title, R.string.tune_b_classic_batch_help,
            512, 16384, SyncTuning.DEFAULT.classicBatchBytes, ::bytes,
            { s().classicBatchBytes }, { v -> updateS { it.copy(classicBatchBytes = v) } })
        addTenthsMsRow(bodyBClassic, "b_classic_coalesce",
            R.string.tune_b_classic_coalesce_title, R.string.tune_b_classic_coalesce_help,
            0, 200, SyncTuning.DEFAULT.classicCoalesceTenthsMs,
            { s().classicCoalesceTenthsMs }, { v -> updateS { it.copy(classicCoalesceTenthsMs = v) } })
        addIntRow(bodyBClassic, "b_classic_ack_group",
            R.string.tune_b_classic_ack_group_title, R.string.tune_b_classic_ack_group_help,
            1, 16, SyncTuning.DEFAULT.classicAckGroupMax, ::count,
            { s().classicAckGroupMax }, { v -> updateS { it.copy(classicAckGroupMax = v) } })
        addIntRow(bodyBClassic, "b_bt_max_record",
            R.string.tune_b_bt_max_record_title, R.string.tune_b_bt_max_record_help,
            512, 16384, SyncTuning.DEFAULT.btMaxRecordBytes, ::bytes,
            { s().btMaxRecordBytes }, { v -> updateS { it.copy(btMaxRecordBytes = v) } })

        // Group B6: Wi-Fi Aware & non-Coded split (Auto-synced to A)
        val bodyBAware = attachGroup(
            R.id.group_b_aware_header, R.id.group_b_aware_title, R.id.group_b_aware_summary,
            R.id.group_b_aware_body, R.string.tune_group_b_aware, R.string.tune_badge_sync,
            expandedInitially = false,
            modifiedCount = {
                val t = s(); val d = SyncTuning.DEFAULT
                listOf(
                    t.awareTcpNoDelay != d.awareTcpNoDelay,
                    t.nonCodedDownloadSplitBytes != d.nonCodedDownloadSplitBytes
                ).count { it }
            }
        )
        addToggleRow(bodyBAware, "b_aware_nodelay",
            R.string.tune_b_aware_nodelay_title, R.string.tune_b_aware_nodelay_help,
            { s().awareTcpNoDelay }, { v -> updateS { it.copy(awareTcpNoDelay = v) } })
        addIntRow(bodyBAware, "b_non_coded_split",
            R.string.tune_b_non_coded_split_title, R.string.tune_b_non_coded_split_help,
            0, 1500, SyncTuning.DEFAULT.nonCodedDownloadSplitBytes, ::splitBytes,
            { s().nonCodedDownloadSplitBytes }, { v -> updateS { it.copy(nonCodedDownloadSplitBytes = v) } },
            extraValidator = { it == 0 || it in 512..1500 },
            rangeTextProvider = { _, hi -> "${activity.getString(R.string.tune_split_off_bytes)}, 512–$hi" })

        // Group B7: Receiver Advanced (B only)
        val bodyBAdvanced = attachGroup(
            R.id.group_b_advanced_header, R.id.group_b_advanced_title, R.id.group_b_advanced_summary,
            R.id.group_b_advanced_body, R.string.tune_group_b_advanced, R.string.tune_badge_b,
            expandedInitially = false,
            modifiedCount = {
                val t = b(); val d = ReceiverTuning.DEFAULT
                listOf(
                    t.dnsCacheEnabled != d.dnsCacheEnabled,
                    t.dnsCacheMaxEntries != d.dnsCacheMaxEntries,
                    t.dnsCacheMaxTtlSec != d.dnsCacheMaxTtlSec,
                    t.dnsSlowAlertSec != d.dnsSlowAlertSec,
                    t.codedTunRetryEnabled != d.codedTunRetryEnabled,
                    t.codedTunRetryBudgetMs != d.codedTunRetryBudgetMs,
                    t.receiverSetupTimeoutSec != d.receiverSetupTimeoutSec,
                    t.autoSwitchHeadStartSec != d.autoSwitchHeadStartSec
                ).count { it }
            }
        )
        addToggleRow(bodyBAdvanced, "b_dns_cache",
            R.string.tune_b_dns_cache_title, R.string.tune_b_dns_cache_help,
            { b().dnsCacheEnabled }, { v -> updateB { it.copy(dnsCacheEnabled = v) } })
        addIntRow(bodyBAdvanced, "b_dns_cache_entries",
            R.string.tune_b_dns_cache_entries_title, R.string.tune_b_dns_cache_entries_help,
            32, 2048, ReceiverTuning.DEFAULT.dnsCacheMaxEntries, ::count,
            { b().dnsCacheMaxEntries }, { v -> updateB { it.copy(dnsCacheMaxEntries = v) } })
        addIntRow(bodyBAdvanced, "b_dns_cache_ttl",
            R.string.tune_b_dns_cache_ttl_title, R.string.tune_b_dns_cache_ttl_help,
            30, 1800, ReceiverTuning.DEFAULT.dnsCacheMaxTtlSec, ::sec,
            { b().dnsCacheMaxTtlSec }, { v -> updateB { it.copy(dnsCacheMaxTtlSec = v) } })
        addIntRow(bodyBAdvanced, "b_dns_slow_sec",
            R.string.tune_b_dns_slow_sec_title, R.string.tune_b_dns_slow_sec_help,
            2, 30, ReceiverTuning.DEFAULT.dnsSlowAlertSec, ::sec,
            { b().dnsSlowAlertSec }, { v -> updateB { it.copy(dnsSlowAlertSec = v) } })
        addToggleRow(bodyBAdvanced, "b_tun_retry",
            R.string.tune_b_tun_retry_title, R.string.tune_b_tun_retry_help,
            { b().codedTunRetryEnabled }, { v -> updateB { it.copy(codedTunRetryEnabled = v) } })
        addIntRow(bodyBAdvanced, "b_tun_retry_budget",
            R.string.tune_b_tun_retry_budget_title, R.string.tune_b_tun_retry_budget_help,
            5, 100, ReceiverTuning.DEFAULT.codedTunRetryBudgetMs, ::ms,
            { b().codedTunRetryBudgetMs }, { v -> updateB { it.copy(codedTunRetryBudgetMs = v) } })
        addIntRow(bodyBAdvanced, "b_setup_timeout",
            R.string.tune_b_setup_timeout_title, R.string.tune_b_setup_timeout_help,
            30, 300, ReceiverTuning.DEFAULT.receiverSetupTimeoutSec, ::sec,
            { b().receiverSetupTimeoutSec }, { v -> updateB { it.copy(receiverSetupTimeoutSec = v) } })
        addIntRow(bodyBAdvanced, "b_auto_switch_delay",
            R.string.tune_b_auto_switch_delay_title, R.string.tune_b_auto_switch_delay_help,
            0, 30, ReceiverTuning.DEFAULT.autoSwitchHeadStartSec, ::sec,
            { b().autoSwitchHeadStartSec }, { v -> updateB { it.copy(autoSwitchHeadStartSec = v) } })

        // Reset buttons
        val resetA = activity.findViewById<Button>(R.id.a_reset_defaults)
        resetA.setOnClickListener {
            confirmReset(R.string.tune_reset_a, R.string.tune_reset_a_confirm) {
                ProviderTuning.reset(choices)
            }
        }
        valueControls.add(resetA)

        val resetB = activity.findViewById<Button>(R.id.b_reset_defaults)
        resetB.setOnClickListener {
            confirmReset(R.string.tune_reset_b, R.string.tune_reset_b_confirm) {
                ReceiverTuning.reset(choices)
                SyncTuning.reset(choices)
            }
        }
        valueControls.add(resetB)
    }
}
