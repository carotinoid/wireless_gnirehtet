package io.github.carotinoid.wgni

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executors

// A legacy 1M beacon carries only one role-specific UUID. Its presence is a
// discovery hint. RFCOMM must still authenticate the peer on the selected link.
@SuppressLint("MissingPermission")
internal class ClassicBeacon(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    service: UUID,
    private val found: (BluetoothDevice?) -> Unit,
    private val status: (String) -> Unit,
    private val budget: ScanWindow? = null
) : Closeable {
    private val advertised = ParcelUuid(BluetoothProtocol.beaconRoleId(service, host))
    private val wanted = ParcelUuid(BluetoothProtocol.beaconRoleId(service, !host))
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val scans = Executors.newSingleThreadExecutor()
    private var scan: Search? = null
    private var ad: Announcement? = null
    private var allowScan = true
    private var started = false
    private var closed = false
    private var reverse = false
    private var fast = !host
    private var applied = fast
    private var nextChange = 0L
    private var nextReport = 0L
    private var nextCheck = 0L
    private var hinted = false

    fun start(scan: Boolean = true) {
        if (started || closed) return
        started = true
        applied = fast
        allowScan = scan
        if (allowScan) startScan()
        if (!closed && (host || reverse)) advertise()
    }

    fun reverseReady() {
        if (host || closed) return
        reverse = true
        if (started) advertise()
    }

    fun stopReverse() {
        if (host) return
        reverse = false
        ad?.stop()
    }

    // Android has no in-place scan mode update. Keep B's scan throughout all
    // reverse windows. Coalesce host changes to leave scan slots for LE Coded.
    fun setFast(fast: Boolean) {
        if (!host || closed || this.fast == fast) return
        this.fast = fast
        main.removeCallbacks(change)
        if (started && fast != applied) main.postAtTime(change, maxOf(nextChange, SystemClock.uptimeMillis()))
    }

    private val change = Runnable {
        if (!closed && fast != applied) {
            nextChange = SystemClock.uptimeMillis() + 16_000L
            applied = fast
            scan?.stop()
            ad?.stop()
            if (allowScan) startScan()
            if (!closed) advertise()
        }
    }

    private fun allowed(permission: String) = context.checkSelfPermission(permission) == PERMISSION_GRANTED

    private fun advertise() {
        ad?.let {
            if (it.active) status("advertising")
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 31 && !allowed(BLUETOOTH_ADVERTISE)) return status("advertiseFailed")
            val radio = adapter?.bluetoothLeAdvertiser ?: return status("advertiseFailed")
            val settings = AdvertiseSettings.Builder().setConnectable(false)
                .setAdvertiseMode(if (applied) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                    else AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).build()
            val data = AdvertiseData.Builder().addServiceUuid(advertised).build()
            val callback = Announcement(radio)
            ad = callback
            main.postDelayed(callback.timeout, 5_000)
            radio.startAdvertising(settings, data, callback)
        } catch (_: RuntimeException) {
            ad?.stop()
            status("advertiseFailed")
        }
    }

    private inner class Announcement(val radio: BluetoothLeAdvertiser) : AdvertiseCallback() {
        var active = false
        val timeout = Runnable {
            if (ad === this && !active) {
                stop()
                status("advertiseFailed")
            }
        }

        override fun onStartFailure(errorCode: Int) = timeout.run()

        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            if (ad !== this || active) return
            main.removeCallbacks(timeout)
            active = true
            status("advertising")
        }

        fun stop() {
            ad = null
            main.removeCallbacks(timeout)
            runCatching { radio.stopAdvertising(this) }
        }
    }

    private val retryScan = Runnable { if (!closed) startScan() }

    private fun startScan() {
        // Another LE search may use a slot during the wait. Only defer the
        // hint scan, so B can still advertise a reverse listener immediately.
        val wait = budget?.delay(SystemClock.elapsedRealtime(), helper = true) ?: 0L
        if (wait > 0) {
            main.postDelayed(retryScan, wait)
            return
        }
        val radio = runCatching {
            val allowed = if (Build.VERSION.SDK_INT >= 31) allowed(BLUETOOTH_SCAN) else
                allowed(ACCESS_FINE_LOCATION) && context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
            if (allowed) adapter?.bluetoothLeScanner else null
        }.getOrNull() ?: return status("scanFailed")
        val filter = ScanFilter.Builder().setServiceUuid(wanted).build()
        val settings = ScanSettings.Builder().setLegacy(true).setPhy(PHY_LE_1M)
            .setScanMode(if (applied) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER).build()
        val callback = Search(radio)
        scan = callback
        // Reserve on the main thread before another helper can start.
        budget?.started(SystemClock.elapsedRealtime())
        // Registration can block. Stop on the same executor even on cancellation.
        scans.execute {
            try {
                radio.startScan(listOf(filter), settings, callback)
                main.post { if (scan === callback) status("scanning") }
            } catch (_: RuntimeException) {
                main.post { callback.failed() }
            }
        }
    }

    private inner class Search(val radio: BluetoothLeScanner) : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (scan !== this) return
            budget?.failed(SystemClock.elapsedRealtime(), errorCode)
            failed()
        }

        fun failed() {
            if (scan !== this) return
            stop()
            status("scanFailed")
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scan !== this || !result.isLegacy || result.primaryPhy != PHY_LE_1M ||
                wanted !in result.scanRecord?.serviceUuids.orEmpty()) return
            val now = SystemClock.elapsedRealtime()
            if (now < nextCheck) return
            nextCheck = now + 1_000
            val hint = runCatching { classicHint(result.device) }.getOrNull()
            if (now < nextReport && (hinted || hint == null)) return
            nextReport = now + 5_000
            hinted = hint != null
            found(hint)
        }

        fun stop() {
            scan = null
            scans.execute { runCatching { radio.stopScan(this) } }
        }
    }

    // LE private addresses are not BR/EDR addresses. Never reinterpret one
    // as a Classic MAC, or match devices by name or signal strength.
    private fun classicHint(device: BluetoothDevice): BluetoothDevice? {
        val type = device.type
        if (type != DEVICE_TYPE_DUAL && type != DEVICE_TYPE_CLASSIC) return null
        if (Build.VERSION.SDK_INT >= 35) {
            when (device.addressType) {
                ADDRESS_TYPE_RANDOM, ADDRESS_TYPE_ANONYMOUS -> return null
                ADDRESS_TYPE_PUBLIC -> if (type == DEVICE_TYPE_DUAL) return device
                ADDRESS_TYPE_UNKNOWN -> Unit // A known bond can still corroborate Classic support.
            }
        }
        return device.takeIf { it.bondState == BOND_BONDED }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(change)
        main.removeCallbacks(retryScan)
        ad?.stop()
        scan?.stop()
        scans.shutdown()
    }
}
