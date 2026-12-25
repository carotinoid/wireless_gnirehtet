package io.github.carotinoid.wgni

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
    private var confirmAt = 0L
    private var closed = false
    private var last: Boolean? = null
    private val check = Runnable { refresh() }
    var estimated = false
        private set

    fun approval(seconds: Int) {
        if (closed) return
        if (seconds > 0) {
            val now = SystemClock.elapsedRealtime()
            until = now + seconds.coerceAtMost(300) * 1000L
            // Android may report its previous mode for a short time on return.
            confirmAt = now + 1_000L
        }
        refresh()
    }

    @SuppressLint("MissingPermission")
    fun refresh() {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        val mode = runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            when {
                adapter?.isEnabled != true -> {
                    confirmAt = 0L
                    false
                }
                Build.VERSION.SDK_INT >= 31 &&
                    context.checkSelfPermission(BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED -> null
                else -> adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
            }
        }.getOrNull()
        if (mode == true || now >= confirmAt) confirmAt = 0L
        val estimate = (mode == null || confirmAt > now) && now < until
        if (mode == false && !estimate) until = 0L
        publish(mode == true || estimate, mode == null || estimate)
        schedule()
    }

    private fun publish(visible: Boolean, estimate: Boolean) {
        if (last == visible && estimated == estimate) return
        estimated = estimate
        last = visible
        changed(visible)
    }

    private fun schedule() {
        main.removeCallbacks(check)
        if (closed || last != true) return
        val now = SystemClock.elapsedRealtime()
        // Recheck after approval, then poll for changes if a broadcast is missed.
        val delay = when {
            confirmAt > now -> confirmAt - now
            until > now -> minOf(until - now, 15_000L)
            else -> 15_000L
        }
        main.postDelayed(check, delay)
    }

    override fun close() {
        closed = true
        main.removeCallbacks(check)
    }
}
