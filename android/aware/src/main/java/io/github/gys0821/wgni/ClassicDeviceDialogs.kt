package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout

internal class ClassicDeviceDialogs(
    private val activity: Activity,
    private val codes: () -> FixedCodes,
    private val onChange: () -> Unit
) {
    private var current: AlertDialog? = null

    fun dismiss() {
        current?.dismiss()
        current = null
    }

    private fun show(dialog: AlertDialog) {
        dismiss()
        current = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { if (current === dialog) current = null }
        dialog.show()
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    fun pick() {
        if (Link.provider != null) return
        val store = codes()
        val devices = store.readClassicProviders()
        if (devices.isEmpty()) {
            add()
            return
        }
        val selected = store.readSelectedClassicProvider()?.address
        val labels = devices.map { it.label() }.toTypedArray()
        val checked = devices.indexOfFirst { it.address == selected }.coerceAtLeast(0)
        show(AlertDialog.Builder(activity)
            .setTitle(R.string.bt_saved_devices)
            .setSingleChoiceItems(labels, checked) { dialog, index ->
                dialog.dismiss()
                if (Link.provider == null) {
                    runCatching { codes().selectClassicProvider(devices[index].address) }
                    onChange()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create())
    }

    fun add() {
        if (Link.provider != null) return
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(12), pad, 0)
        }
        val addressInput = EditText(activity).apply {
            hint = activity.getString(R.string.bt_device_address_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(17))
        }
        val aliasInput = EditText(activity).apply {
            hint = activity.getString(R.string.bt_device_alias_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(InputFilter.LengthFilter(32))
        }
        container.addView(addressInput)
        container.addView(aliasInput)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.bt_device_add)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .create()
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            val normalized = addressInput.text.toString().trim().uppercase()
            if (!BluetoothAdapter.checkBluetoothAddress(normalized)) {
                addressInput.error = activity.getString(R.string.bt_device_address_invalid)
                return@setOnClickListener
            }
            val alias = aliasInput.text.toString().trim()
            try {
                codes().saveClassicProvider(normalized, alias, select = true)
            } catch (_: Exception) {
                addressInput.error = activity.getString(R.string.storage_error)
                return@setOnClickListener
            }
            dismiss()
            onChange()
        }
    }

    fun rename(device: SavedClassicProvider) {
        if (Link.provider != null) return
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(12), pad, 0)
        }
        val aliasInput = EditText(activity).apply {
            hint = activity.getString(R.string.bt_device_alias_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(InputFilter.LengthFilter(32))
            setText(device.alias)
            setSelection(length())
        }
        container.addView(aliasInput)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.bt_device_alias)
            .setMessage(device.address)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .create()
        show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (Link.provider != null) return@setOnClickListener
            try {
                codes().renameClassicProvider(device.address, aliasInput.text.toString())
            } catch (_: Exception) {
                aliasInput.error = activity.getString(R.string.storage_error)
                return@setOnClickListener
            }
            dismiss()
            onChange()
        }
    }

    fun remove(device: SavedClassicProvider) {
        if (Link.provider != null) return
        show(AlertDialog.Builder(activity)
            .setTitle(R.string.bt_device_delete)
            .setMessage(activity.getString(R.string.bt_device_delete_confirm, device.label()))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.bt_device_delete) { _, _ ->
                if (Link.provider == null) {
                    runCatching { codes().removeClassicProvider(device.address) }
                    onChange()
                }
            }
            .create())
    }
}
