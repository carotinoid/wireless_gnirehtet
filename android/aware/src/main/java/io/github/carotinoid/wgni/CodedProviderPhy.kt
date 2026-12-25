package io.github.carotinoid.wgni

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

// B's PHY option affects its own transmitter. A requests S=8 on the existing
// authenticated CoC peer. Never initiate a second connection. Android can
// report the PHY, but cannot tell us whether the controller chose S=2 or S=8.
@SuppressLint("MissingPermission")
internal class CodedProviderPhy(
    private val context: Context,
    private val main: Handler,
    private val device: BluetoothDevice,
    private val report: (coding: Int, success: Boolean) -> Unit
) : Closeable {
    private var closed = false
    private var started = false
    private var retried = false
    private var next = 0L
    private var current: Registration? = null
    @Volatile private var preferredCoding = 8
    private val phyOption get() = if (preferredCoding == 2) PHY_OPTION_S2 else PHY_OPTION_S8
    private val retry = Runnable { applyPreference() }

    // Apply an explicitly synced coding choice before the provider starts its
    // one-shot PHY request. Legacy hints cannot override this preference.
    fun setPreferredCoding(coding: Int) {
        if (!started && (coding == 2 || coding == 8)) preferredCoding = coding
    }

    // Activation and legacy hints share one request. An older B can still
    // signal S=2, but cannot lower A's range preference or restart a retry.
    fun request(coding: Int) {
        if (closed || started || (coding != 2 && coding != 8)) return
        started = true
        applyPreference()
    }

    private fun supported() = runCatching {
        val permission = Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        permission && context.getSystemService(BluetoothManager::class.java)?.adapter?.let {
            it.isEnabled && it.isLeCodedPhySupported
        } == true
    }.getOrDefault(false)

    private fun applyPreference() {
        if (closed || current?.ready == false) return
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
                }
                if (!main.post { opening.opened(server) }) runCatching { server.getOrNull()?.close() }
            }
            return
        }
        registration.pending = registration.connected
        try {
            requireNotNull(registration.server).setPreferredPhy(device, PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, phyOption)
        } catch (e: RuntimeException) {
            return failed(transient = e is IllegalStateException)
        }
        next = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
        // Only the request was issued. Android does not expose the coding.
        if (registration.connected) report(preferredCoding, true)
        else main.postDelayed(registration.unconfirmed, CONFIRM_TIMEOUT_MS)
    }

    private inner class Registration : BluetoothGattServerCallback() {
        var server: BluetoothGattServer? = null
        var connected = false
            private set
        private var bestEffort = false
        val ready get() = server != null && (connected || bestEffort)
        @Volatile var pending = false

        // Some controllers omit the connection replay. Keep the handle for
        // best-effort hints, but do not report success on a silent return.
        val timeout = Runnable {
            if (current === this && !ready) {
                if (server == null) {
                    // Do not launch another worker behind a blocked registration.
                    close()
                    report(preferredCoding, false)
                } else {
                    bestEffort = true
                    applyPreference()
                }
            }
        }
        val unconfirmed = Runnable {
            if (current === this && !connected) report(preferredCoding, false)
        }

        fun opened(result: Result<BluetoothGattServer?>) {
            if (current !== this) {
                runCatching { result.getOrNull()?.close() }
                return
            }
            server = result.getOrNull() ?: return failed(
                transient = result.isSuccess || result.exceptionOrNull() is IllegalStateException)
            main.removeCallbacks(timeout)
            if (connected) applyPreference() else main.postDelayed(timeout, PEER_TIMEOUT_MS)
        }

        // Android can add the peer to this server before or after open returns.
        // If the mapping was late, the best-effort request may have been
        // silently ignored. Reapply it once on this same handle.
        private fun mapped(phyEvent: Boolean = false) {
            if (connected) return
            connected = true
            if (server == null) return
            main.removeCallbacks(timeout)
            val answered = phyEvent && main.hasCallbacks(unconfirmed)
            main.removeCallbacks(unconfirmed)
            if (answered) report(preferredCoding, true)
            else if (bestEffort && SystemClock.uptimeMillis() < next) main.postAtTime(retry, next)
            else applyPreference()
        }

        override fun onConnectionStateChange(peer: BluetoothDevice, status: Int, newState: Int) {
            if (peer != device) return
            main.post {
                if (current !== this) return@post
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close()
                    if (!connected) report(preferredCoding, false)
                } else if (newState == BluetoothProfile.STATE_CONNECTED) mapped()
            }
        }

        override fun onPhyUpdate(peer: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            if (peer != device) return
            val request = pending
            main.post {
                if (current !== this || pending != request) return@post
                if (!request) {
                    // A matching PHY event is also evidence of the mapping,
                    // even if this controller never replayed CONNECTED.
                    if (bestEffort && status == BluetoothGatt.GATT_SUCCESS &&
                        txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED) mapped(phyEvent = true)
                    return@post
                }
                pending = false
                if (status != BluetoothGatt.GATT_SUCCESS || txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                    failed(transient = status == BluetoothGatt.GATT_FAILURE ||
                        status == BluetoothGatt.GATT_CONNECTION_CONGESTED)
                }
            }
        }
    }

    private fun failed(transient: Boolean = false) {
        retire()
        // Only retry after registration returned. Retiring the old handle
        // keeps late callbacks from being attributed to the new request.
        if (transient && !retried) {
            retried = true
            main.postDelayed(retry, MIN_INTERVAL_MS)
        } else report(preferredCoding, false)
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
        main.removeCallbacks(retry)
        retire()
    }

    private companion object {
        const val MIN_INTERVAL_MS = 5_000L
        const val OPEN_TIMEOUT_MS = 12_000L
        const val PEER_TIMEOUT_MS = 5_000L
        const val CONFIRM_TIMEOUT_MS = 4_000L
    }
}
