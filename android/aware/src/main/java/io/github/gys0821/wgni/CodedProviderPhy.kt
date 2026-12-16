package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable
import kotlin.concurrent.thread

// B's PHY option affects its own transmitter. A requests the same option on
// the existing CoC peer. No GATT connection or service is needed. Android can
// report the PHY, but cannot tell us whether the controller chose S=2 or S=8.
@SuppressLint("MissingPermission")
internal class CodedProviderPhy(
    private val context: Context,
    private val main: Handler,
    private val device: BluetoothDevice,
    private val report: (coding: Int, success: Boolean) -> Unit
) : Closeable {
    private var closed = false
    private var desired = 0
    private var issued = 0
    private var next = 0L
    private var current: Registration? = null
    private val applyLatest = Runnable { applyPreference() }

    // Serialized on main with close(). Keep just the newest authenticated hint
    // during server registration or a burst of changes.
    fun request(coding: Int) {
        if (closed || (coding != 2 && coding != 8)) return
        desired = coding
        main.removeCallbacks(applyLatest)
        if (desired == issued || current?.opening == true) return
        if (SystemClock.uptimeMillis() < next) main.postAtTime(applyLatest, next)
        else applyPreference()
    }

    private fun supported() = runCatching {
        val permission = Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        permission && context.getSystemService(BluetoothManager::class.java)?.adapter?.let {
            it.isEnabled && it.isLeCodedPhySupported
        } == true
    }.getOrDefault(false)

    private fun applyPreference() {
        if (closed || desired == issued) return
        // No request ID is returned by Android. If a previous update never
        // completed, retire its callback before sending another preference.
        if (current?.pending != null) retire()
        if (!supported()) return failed()
        val registration = current
        if (registration == null) {
            val opening = Registration()
            current = opening
            // openGattServer waits synchronously for registration on some stacks.
            thread(name = "WGNI PHY") {
                val server = runCatching {
                    context.getSystemService(BluetoothManager::class.java)?.openGattServer(context, opening)
                }.getOrNull()
                if (!main.post { opening.opened(server) }) runCatching { server?.close() }
            }
            return
        }
        val option = if (desired == 2) PHY_OPTION_S2 else PHY_OPTION_S8
        registration.pending = Any()
        try {
            requireNotNull(registration.server).setPreferredPhy(device, PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, option)
        } catch (_: RuntimeException) {
            return failed()
        }
        issued = desired
        next = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
        report(issued, true)
    }

    private inner class Registration : BluetoothGattServerCallback() {
        var server: BluetoothGattServer? = null
        val opening get() = server == null
        @Volatile var pending: Any? = null

        fun opened(result: BluetoothGattServer?) {
            if (current !== this) {
                runCatching { result?.close() }
                return
            }
            server = result ?: return failed()
            applyPreference()
        }

        override fun onPhyUpdate(peer: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            if (peer != device) return
            val request = pending ?: return
            main.post {
                if (current !== this || pending !== request) return@post
                pending = null
                if (status != BluetoothGatt.GATT_SUCCESS || txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                    val rejected = issued
                    issued = 0
                    retire()
                    report(rejected, false)
                }
            }
        }
    }

    private fun failed() {
        retire()
        issued = 0
        next = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
        report(desired, false)
    }

    private fun retire() {
        val server = current?.server
        current = null
        runCatching { server?.close() }
    }

    override fun close() {
        closed = true
        main.removeCallbacks(applyLatest)
        retire()
    }

    private companion object {
        const val MIN_INTERVAL_MS = 5_000L
    }
}
