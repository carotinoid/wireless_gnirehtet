package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_SCAN
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable

// A listening RFCOMM socket survives the system's discoverability grant. Track
// these separately. A need not request scan permission just to host a service.
internal class ClassicVisibility(
    private val context: Context,
    private val main: Handler,
    private val changed: (Boolean) -> Unit
) : Closeable {
    private var until = 0L
    private var closed = false
    private var last: Boolean? = null
    private val check = Runnable { refresh() }

    fun approval(seconds: Int) {
        if (closed) return
        if (seconds > 0) {
            until = SystemClock.elapsedRealtime() + seconds.coerceAtMost(300) * 1000L
            // Android may report its previous mode for a short time on return.
            publish(true)
            schedule()
        } else refresh()
    }

    @SuppressLint("MissingPermission")
    fun refresh() {
        if (closed) return
        val mode = runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            when {
                adapter?.isEnabled != true -> false
                Build.VERSION.SDK_INT >= 31 &&
                    context.checkSelfPermission(BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED -> null
                else -> adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
            }
        }.getOrNull()
        if (mode == false) until = 0
        publish(mode ?: (until > SystemClock.elapsedRealtime()))
        schedule()
    }

    private fun publish(visible: Boolean) {
        if (last == visible) return
        last = visible
        changed(visible)
    }

    private fun schedule() {
        main.removeCallbacks(check)
        if (closed || last != true) return
        val remaining = until - SystemClock.elapsedRealtime()
        // If visibility predates this session, its expiry is unknown.
        main.postDelayed(check, if (remaining > 0) remaining else 15_000L)
    }

    override fun close() {
        closed = true
        main.removeCallbacks(check)
    }
}
