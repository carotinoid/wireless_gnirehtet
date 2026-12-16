package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable
import kotlin.concurrent.thread

// B's PHY option affects its own transmitter. A requests the same option on
// the existing CoC peer. Never initiate a second connection. Android can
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
        if (desired == issued || current?.ready == false) return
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
        if (closed || desired == issued || current?.ready == false) return
        // No request ID is returned by Android. If a previous update never
        // completed, retire its callback before sending another preference.
        if (current?.pending != null) retire()
        if (!supported()) return failed()
        val registration = current
        if (registration == null) {
            val opening = Registration()
            current = opening
            main.postDelayed(opening.timeout, OPEN_TIMEOUT_MS)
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
        registration.pending = if (registration.connected) Any() else null
        try {
            requireNotNull(registration.server).setPreferredPhy(device, PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, option)
        } catch (_: RuntimeException) {
            return failed()
        }
        issued = desired
        next = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
        // Only the request was issued. Android does not expose the coding.
        if (registration.connected) report(issued, true)
        else main.postDelayed(registration.unconfirmed, CONFIRM_TIMEOUT_MS)
    }

    private inner class Registration : BluetoothGattServerCallback() {
        var server: BluetoothGattServer? = null
        var connected = false
            private set
        private var bestEffort = false
        val ready get() = server != null && (connected || bestEffort)
        @Volatile var pending: Any? = null

        // Some controllers omit the connection replay. Keep the handle for
        // best-effort hints, but do not report success on a silent return.
        val timeout = Runnable {
            if (current === this && !ready) {
                if (server == null) {
                    // Do not launch another worker behind a blocked registration.
                    close()
                    report(desired, false)
                } else {
                    bestEffort = true
                    applyPreference()
                }
            }
        }
        val unconfirmed = Runnable {
            if (current === this && !connected) report(issued, false)
        }

        fun opened(result: BluetoothGattServer?) {
            if (current !== this) {
                runCatching { result?.close() }
                return
            }
            server = result ?: return failed()
            main.removeCallbacks(timeout)
            if (connected) applyPreference() else main.postDelayed(timeout, PEER_TIMEOUT_MS)
        }

        // Android can add the peer to this server before or after open returns.
        // If the mapping was late, retry just the latest request at the normal
        // rate limit. The previous call may have been silently ignored.
        private fun mapped(phyEvent: Boolean = false) {
            if (connected) return
            connected = true
            if (server == null) return
            main.removeCallbacks(timeout)
            val answered = phyEvent && main.hasCallbacks(unconfirmed)
            main.removeCallbacks(unconfirmed)
            if (answered) report(issued, true)
            else if (bestEffort) issued = 0
            request(desired)
        }

        override fun onConnectionStateChange(peer: BluetoothDevice, status: Int, newState: Int) {
            if (peer != device) return
            main.post {
                if (current !== this) return@post
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close()
                    if (!connected) report(desired, false)
                } else if (newState == BluetoothProfile.STATE_CONNECTED) mapped()
            }
        }

        override fun onPhyUpdate(peer: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            if (peer != device) return
            val request = pending
            main.post {
                if (current !== this || pending !== request) return@post
                if (request == null) {
                    // A matching PHY event is also evidence of the mapping,
                    // even if this controller never replayed CONNECTED.
                    if (bestEffort && status == BluetoothGatt.GATT_SUCCESS &&
                        txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED) mapped(phyEvent = true)
                    return@post
                }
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
        val registration = current ?: return
        current = null
        main.removeCallbacks(registration.timeout)
        main.removeCallbacks(registration.unconfirmed)
        runCatching { registration.server?.close() }
    }

    override fun close() {
        closed = true
        main.removeCallbacks(applyLatest)
        retire()
    }

    private companion object {
        const val MIN_INTERVAL_MS = 5_000L
        const val OPEN_TIMEOUT_MS = 12_000L
        const val PEER_TIMEOUT_MS = 5_000L
        const val CONFIRM_TIMEOUT_MS = 4_000L
    }
}
