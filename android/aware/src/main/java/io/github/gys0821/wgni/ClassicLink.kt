package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass.Device.Major
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.Closeable
import java.util.UUID

// Classic inquiry finds devices, not services. Resolve the code-specific SDP
// record before opening RFCOMM. Neither a name nor a bond proves identity.
// Android's unbonded socket is used only through BluetoothProtocol in Transfer.
@SuppressLint("MissingPermission")
internal class ClassicLink(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val service: UUID,
    private val progress: () -> Unit,
    ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private companion object {
        const val MAX_NEARBY = 32
        const val MAX_PENDING = 4
        const val SPACING_MS = 1_500L
        const val SDP_TIMEOUT_MS = 7_000L
    }

    private data class Candidate(val device: BluetoothDevice, val hint: Boolean, val phone: Boolean, val rssi: Short)
    private val priority = compareBy<Candidate>({ it.hint }, { it.phone }, { it.rssi })
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val connector = BluetoothConnector(main, { socket ->
        if (host) progress()
        ready(socket)
    }, fail)
    private val target = ParcelUuid(service)
    private val nearby = linkedMapOf<BluetoothDevice, Candidate>()
    private val pending = mutableMapOf<BluetoothDevice, Runnable>()
    private val expired = mutableSetOf<BluetoothDevice>()
    private var nextQueryAt = 0L
    private var matched: BluetoothDevice? = null
    // Set only on B for a WG03 attempt. Android may return the primary
    // service's UUID from an earlier SDP record during listener rotation.
    var previousService: UUID? = null
    private var previous: BluetoothDevice? = null
    val usedPrevious: Boolean get() = matched != null && counters.reused
    private var counters = ClassicStats()
    val stats: ClassicStats get() = counters
    private var registered = false
    private var scanning = false
    private var ownInquiry = false
    private var closed = false
    var provider: BluetoothDevice? = null
        private set

    fun start(resume: BluetoothDevice?) {
        if (closed || registered || provider != null) return
        when {
            host -> connector.listen({ adapter.listenUsingInsecureRfcommWithServiceRecord("WGNI", service) })
            // A may no longer be discoverable. This still repeats SDP lookup,
            // both code proofs and the receiver's pinned sharing-window check.
            resume != null -> {
                counters = counters.copy(reused = true)
                connect(resume)
            }
            else -> {
                val filter = IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_FOUND)
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                    addAction(BluetoothDevice.ACTION_UUID)
                }
                // The Bluetooth system process has its own UID. Only accept
                // SDP results for a device found and queried by this attempt.
                if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                else context.registerReceiver(receiver, filter)
                registered = true
                scan.run()
            }
        }
    }

    private fun guarded(action: () -> Unit) {
        if (closed || !registered) return
        try {
            action()
        } catch (e: SecurityException) {
            fail(Fault.BT_PERMISSION, e)
        } catch (e: RuntimeException) {
            fail(Fault.BT_SCAN, e)
        }
    }

    // Let Android finish its inquiry before starting SDP. Some stacks queue
    // service queries behind discovery. Bound both waits if broadcasts are lost.
    private val scan = Runnable {
        guarded {
            scanning = true
            ownInquiry = !adapter.isDiscovering
            if (ownInquiry && !adapter.startDiscovery()) {
                ownInquiry = false
                scanning = false
                fail(Fault.BT_SCAN, null)
            } else main.postDelayed(inquiryTimeout, 16_000)
        }
    }

    private val inquiryTimeout = Runnable {
        guarded {
            if (scanning) {
                if (ownInquiry) adapter.cancelDiscovery()
                finishScan()
            }
        }
    }

    private fun finishScan() {
        main.removeCallbacks(inquiryTimeout)
        scanning = false
        ownInquiry = false
        scheduleQuery()
    }

    // Android can queue requests internally. Space them even when the previous
    // call failed immediately, but do not let one silent device block the rest.
    private val probe = Runnable { guarded(::queryNext) }

    private fun scheduleQuery() {
        if (nearby.isEmpty()) {
            if (pending.isEmpty() && previous == null) main.postDelayed(scan, 1_000)
        } else if (pending.size < MAX_PENDING && !main.hasCallbacks(probe)) {
            main.postAtTime(probe, maxOf(SystemClock.uptimeMillis(), nextQueryAt))
        }
    }

    private fun queryNext() {
        // cancelDiscovery() is asynchronous, and another app may be scanning.
        // Leave its inquiry alone. LinkService bounds the overall attempt.
        if (adapter.isDiscovering) {
            main.postDelayed(probe, 500)
            return
        }
        matched?.let { return connect(it) }
        val next = nearby.values.maxWithOrNull(priority)?.device ?: return
        nearby.remove(next)
        nextQueryAt = SystemClock.uptimeMillis() + SPACING_MS
        counters = counters.copy(queried = counters.queried + 1)
        if (next.fetchUuidsWithSdp()) {
            expired.remove(next)
            val timeout = Runnable {
                guarded {
                    pending.remove(next)
                    expired.add(next)
                    counters = counters.copy(timedOut = counters.timedOut + 1)
                    scheduleQuery()
                }
            }
            pending[next] = timeout
            main.postDelayed(timeout, SDP_TIMEOUT_MS)
        } else counters = counters.copy(missed = counters.missed + 1)
        scheduleQuery()
    }

    @Suppress("DEPRECATION")
    private fun found(device: BluetoothDevice, intent: Intent) {
        if (device.type == BluetoothDevice.DEVICE_TYPE_LE) return
        // A cached UUID only changes the order. Always query the SDP record
        // again: the sharing or standby secret may have changed.
        val hint = device.uuids?.contains(target) == true
        val major = intent.getParcelableExtra<android.bluetooth.BluetoothClass>(
            BluetoothDevice.EXTRA_CLASS)?.majorDeviceClass
        val phone = major == Major.PHONE || major == Major.COMPUTER
        if (!hint && !phone && major != null && major != Major.UNCATEGORIZED && major != Major.MISC) return
        val seen = Candidate(device, hint, phone, intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE))
        val old = nearby[device]
        if (old != null) {
            if (priority.compare(seen, old) > 0) nearby[device] = seen
            return
        }
        if (nearby.size == MAX_NEARBY) {
            val weakest = nearby.values.minWithOrNull(priority) ?: return
            if (priority.compare(seen, weakest) <= 0) return
            nearby.remove(weakest.device)
        }
        nearby[device] = seen
        counters = counters.copy(found = counters.found + 1)
    }

    private val fallback = Runnable {
        guarded {
            val device = previous ?: return@guarded
            // This is only a device hint. RFCOMM still resolves the *current*
            // UUID, and Transfer requires the current secret and window.
            counters = counters.copy(reused = true)
            choose(device)
        }
    }

    private fun choose(device: BluetoothDevice) {
        matched = device
        // A timed-out SDP response can arrive during a repeated inquiry.
        cancelSearch()
        queryNext()
    }

    @Suppress("DEPRECATION")
    private fun result(device: BluetoothDevice, intent: Intent) {
        val timeout = pending.remove(device)
        val late = expired.remove(device)
        if (timeout == null && !late) return
        if (timeout != null) main.removeCallbacks(timeout)
        val services = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
        if (services?.any { it == target } == true) {
            counters = counters.copy(matched = true, late = late)
            choose(device)
        } else if (!late) {
            counters = counters.copy(missed = counters.missed + 1)
            val old = previousService
            if (previous == null && old != null && services?.any { it == ParcelUuid(old) } == true) {
                previous = device
                // Prefer a confirmed current UUID from another outstanding probe.
                main.postDelayed(fallback, 2_000)
            }
            scheduleQuery()
        }
    }

    @Suppress("DEPRECATION")
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = guarded {
            if (matched != null) return@guarded
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> if (scanning) {
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        ?: return@guarded
                    found(device, intent)
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (scanning) finishScan()
                BluetoothDevice.ACTION_UUID -> {
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        ?: return@guarded
                    result(device, intent)
                }
            }
        }
    }

    private fun connect(device: BluetoothDevice) {
        stopDiscovery()
        provider = device
        progress()
        connector.connect { device.createInsecureRfcommSocketToServiceRecord(service) }
    }

    private fun stopDiscovery() {
        if (!registered) return
        registered = false
        cancelSearch()
        context.unregisterReceiver(receiver)
    }

    private fun cancelSearch() {
        main.removeCallbacks(scan)
        main.removeCallbacks(inquiryTimeout)
        main.removeCallbacks(probe)
        main.removeCallbacks(fallback)
        pending.values.forEach { main.removeCallbacks(it) }
        pending.clear()
        expired.clear()
        if (ownInquiry) runCatching { adapter.cancelDiscovery() }
        ownInquiry = false
        nearby.clear()
        scanning = false
    }

    override fun close() {
        if (closed) return
        closed = true
        stopDiscovery()
        connector.close()
    }
}
