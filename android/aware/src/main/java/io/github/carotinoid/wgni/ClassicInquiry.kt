package io.github.carotinoid.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothClass.Device.Major
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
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

// Owned by the main thread. Selection supplies a device for an exact RFCOMM
// service lookup. Only the subsequent protocol exchange authenticates a peer.
@SuppressLint("MissingPermission")
internal class ClassicInquiry(
    private val context: Context,
    private val main: Handler,
    service: UUID,
    previousService: UUID?,
    stats: ClassicStats,
    private val selected: (BluetoothDevice) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private companion object {
        const val MAX_NEARBY = 32
        const val MAX_PENDING = 4
        const val SPACING_MS = 1_500L
        const val SDP_TIMEOUT_MS = 7_000L
        const val FALLBACK_MS = 2_000L
        const val INQUIRY_MS = 16_000L
        const val START_GRACE_MS = 4_000L
    }

    private enum class Hint { NONE, PREVIOUS, CURRENT, CORROBORATED }
    private data class Candidate(
        val device: BluetoothDevice, val hint: Hint, val category: Int, val rssi: Short
    )
    private data class Probe(val candidate: Candidate, val timeout: Runnable)
    private val priority = compareBy<Candidate>({ it.hint }, { it.category }, { it.rssi })
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val target = ParcelUuid(service)
    private val previous = previousService?.let(::ParcelUuid)
    private val nearby = linkedMapOf<BluetoothDevice, Candidate>()
    private val deferred = linkedMapOf<BluetoothDevice, Candidate>()
    private val pending = mutableMapOf<BluetoothDevice, Probe>()
    private val late = linkedSetOf<BluetoothDevice>()
    private val reverseMatches = linkedSetOf<BluetoothDevice>()
    private var dialPending = false
    private val excluded = mutableSetOf<BluetoothDevice>()
    private var fallback: Candidate? = null
    private var chosen: BluetoothDevice? = null
    private var ownInquiry = false
    private var sawStart = false
    private var sawFound = false
    private var pendingCancel = false
    private var requestedAt = 0L
    private var waiting = false
    private var rejected = 0
    private var nextQueryAt = 0L
    private var registered = false
    private var closed = false
    var pausedForReverse = false
        private set
    private var current = stats
    val stats: ClassicStats get() = current

    fun start() {
        if (closed || registered) return
        guarded {
            val filter = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothDevice.ACTION_UUID)
            }
            // Android Bluetooth runs under a different UID.
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            registered = true
            // A previously visible phone may no longer answer inquiry. A bond
            // alone never qualifies a device for a service query or a dial.
            for (device in adapter.bondedDevices.orEmpty()) {
                if (device in excluded || leAddress(device)) continue
                val hint = nearby[device]?.hint ?: cachedHint(device)
                if (hint == Hint.NONE || device.type == BluetoothDevice.DEVICE_TYPE_LE) continue
                current = current.copy(bonded = current.bonded + 1)
                offer(Candidate(device, hint, 0, Short.MIN_VALUE))
            }
            advance()
        }
    }

    // Stop new inquiries and SDP requests while B advertises its reverse socket.
    // Previously requested services can still supply exact matches, one dial at a time.
    fun pauseForReverse() = guarded {
        if (chosen != null || pausedForReverse) return@guarded
        pausedForReverse = true
        main.removeCallbacks(step)
        main.removeCallbacks(useFallback)
        if (ownInquiry) finishInquiry(cancel = true)
    }

    fun resumeAfterReverse() = guarded {
        if (!pausedForReverse) return@guarded
        pausedForReverse = false
        dialPending = false
        reverseMatches.firstOrNull()?.let { return@guarded choose(it) }
        if (fallback != null) main.postDelayed(useFallback, FALLBACK_MS)
        advance()
    }

    fun forwardDialFailed() {
        if (closed || !dialPending) return
        dialPending = false
        schedule()
    }

    fun exclude(device: BluetoothDevice) {
        if (closed || !excluded.add(device)) return
        nearby.remove(device)
        deferred.remove(device)
        late.remove(device)
        reverseMatches.remove(device)
        pending.remove(device)?.let { main.removeCallbacks(it.timeout) }
        if (fallback?.device == device) {
            fallback = null
            main.removeCallbacks(useFallback)
        }
        if (chosen == device) chosen = null
        if (registered) schedule()
    }

    // A matching BLE advertisement can accelerate a lookup only when Android
    // knows that the device also supports Classic. LE private addresses alone
    // must never be used as RFCOMM destinations.
    fun hint(device: BluetoothDevice) {
        if (closed || pausedForReverse || chosen != null || device in excluded) return
        guarded {
            if (leAddress(device)) return@guarded
            val candidate = Candidate(device, Hint.CORROBORATED, 0, Short.MIN_VALUE)
            if (!supportsClassic(device)) {
                retain(deferred, candidate)
                return@guarded
            }
            deferred.remove(device)
            // The beacon can arrive before the owner starts this inquiry.
            // Keep that hint so start() can go straight to the service lookup.
            if (!registered) {
                offer(candidate)
                return@guarded
            }
            val probe = pending[device]
            when {
                probe != null -> pending[device] = probe.copy(candidate = candidate)
                device in late -> considerFallback(candidate)
                else -> offer(candidate)
            }
            if (ownInquiry) finishInquiry(cancel = true)
            else schedule()
        }
    }

    private fun guarded(action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (e: RuntimeException) {
            close()
            fail(if (e is SecurityException) Fault.BT_PERMISSION else Fault.BT_SCAN, e)
        }
    }

    private val step = Runnable { guarded(::advance) }
    private val inquiryTimeout = Runnable { guarded { if (ownInquiry) finishInquiry(cancel = true) } }

    private fun schedule() {
        if (closed || ownInquiry || dialPending) return
        main.removeCallbacks(step)
        val now = SystemClock.uptimeMillis()
        val at = when {
            pausedForReverse -> if (reverseMatches.isEmpty()) return else now
            chosen != null -> now
            nearby.isNotEmpty() && pending.size < MAX_PENDING -> maxOf(now, nextQueryAt)
            pending.isEmpty() && nearby.isEmpty() && fallback == null -> now + 1_000
            else -> return
        }
        main.postAtTime(step, at)
    }

    private fun advance() {
        if (ownInquiry || dialPending) return
        // STARTED / FINISHED are global. FOUND may be directed only to the
        // packages that called startDiscovery. Wait to run our own inquiry.
        if (adapter.isDiscovering) {
            if (!waiting) current = current.copy(busy = current.busy + 1)
            waiting = true
            main.postDelayed(step, 500)
            return
        }
        waiting = false
        if (pausedForReverse) {
            val device = reverseMatches.firstOrNull() ?: return
            reverseMatches.remove(device)
            dialPending = true
            selected(device)
            return
        }
        chosen?.let {
            close()
            selected(it)
            return
        }
        if (nearby.isNotEmpty()) {
            if (pending.size < MAX_PENDING && SystemClock.uptimeMillis() >= nextQueryAt) query()
            schedule()
            return
        }
        if (pending.isNotEmpty() || fallback != null) return
        current = current.copy(requests = current.requests + 1)
        if (!adapter.startDiscovery()) {
            // A different app may have started or stopped inquiry in the gap.
            if (++rejected < 3) main.postDelayed(step, rejected * 1_000L)
            else {
                close()
                fail(Fault.BT_SCAN, null)
            }
            return
        }
        rejected = 0
        ownInquiry = true
        sawStart = false
        sawFound = false
        requestedAt = SystemClock.uptimeMillis()
        // Some devices omit either broadcast, even when FOUND was delivered.
        main.postDelayed(inquiryTimeout, INQUIRY_MS)
    }

    private fun finishInquiry(cancel: Boolean) {
        main.removeCallbacks(inquiryTimeout)
        ownInquiry = false
        if (cancel) {
            pendingCancel = true
            adapter.cancelDiscovery()
        } else {
            pendingCancel = false
            current = current.copy(finished = current.finished + 1)
        }
        // A combined LE and Classic inquiry can initially report LE and
        // upgrade device.type later, without another ACTION_FOUND.
        for (candidate in deferred.values) {
            if (!supportsClassic(candidate.device)) continue
            val promoted = if (candidate.hint == Hint.NONE) candidate.copy(hint = cachedHint(candidate.device))
                else candidate
            offer(promoted)
        }
        deferred.clear()
        schedule()
    }

    private fun supportsClassic(device: BluetoothDevice) = when (device.type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC, BluetoothDevice.DEVICE_TYPE_DUAL -> true
        else -> false
    }

    private fun leAddress(device: BluetoothDevice) = Build.VERSION.SDK_INT >= 35 && when (device.addressType) {
        BluetoothDevice.ADDRESS_TYPE_RANDOM, BluetoothDevice.ADDRESS_TYPE_ANONYMOUS -> true
        else -> false
    }

    private fun cachedHint(device: BluetoothDevice): Hint {
        val services = device.uuids.orEmpty()
        return when {
            target in services -> Hint.CURRENT
            previous != null && previous in services -> Hint.PREVIOUS
            else -> Hint.NONE
        }
    }

    // Bound memory and prefer strong service hints, then likely phones, then
    // signal strength. A misreported class can still be the other handset.
    private fun retain(queue: MutableMap<BluetoothDevice, Candidate>, candidate: Candidate): Boolean {
        val old = queue[candidate.device]
        if (old != null && priority.compare(candidate, old) <= 0) return false
        if (old == null && queue.size == MAX_NEARBY) {
            val weakest = queue.values.minWithOrNull(priority) ?: return false
            current = current.copy(filtered = current.filtered + 1)
            if (priority.compare(candidate, weakest) <= 0) return false
            queue.remove(weakest.device)
        }
        queue[candidate.device] = candidate
        return old == null
    }

    private fun offer(candidate: Candidate) {
        if (retain(nearby, candidate)) current = current.copy(found = current.found + 1)
    }

    @Suppress("DEPRECATION")
    private fun found(intent: Intent) {
        current = current.copy(raw = current.raw + 1)
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        if (!ownInquiry || device == null || device in excluded) {
            current = current.copy(filtered = current.filtered + 1)
            return
        }
        sawFound = true
        pendingCancel = false
        val category = when (intent.getParcelableExtra<BluetoothClass>(BluetoothDevice.EXTRA_CLASS)?.majorDeviceClass) {
            Major.PHONE, Major.COMPUTER -> 2
            null, Major.UNCATEGORIZED, Major.MISC -> 1
            else -> 0
        }
        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
        if (leAddress(device)) {
            current = current.copy(leOnly = current.leOnly + 1)
            return
        }
        val type = device.type
        if (type == BluetoothDevice.DEVICE_TYPE_LE) {
            current = current.copy(leOnly = current.leOnly + 1)
            retain(deferred, Candidate(device, Hint.NONE, category, rssi))
            return
        }
        // A transient UNKNOWN after an LE report does not establish Classic.
        if (type == BluetoothDevice.DEVICE_TYPE_UNKNOWN && device in deferred) {
            current = current.copy(filtered = current.filtered + 1)
            return
        }
        val old = deferred.remove(device)
        val hint = if (old?.hint == Hint.CORROBORATED) old.hint else cachedHint(device)
        offer(Candidate(device, hint, category, rssi))
    }

    private fun query() {
        val candidate = nearby.values.maxWithOrNull(priority) ?: return
        val device = candidate.device
        nearby.remove(device)
        // The controller may also have resolved an UNKNOWN report to LE.
        if (device.type == BluetoothDevice.DEVICE_TYPE_LE) {
            current = current.copy(filtered = current.filtered + 1)
            return
        }
        nextQueryAt = SystemClock.uptimeMillis() + SPACING_MS
        current = current.copy(queried = current.queried + 1)
        if (!device.fetchUuidsWithSdp()) {
            // A rejected request consumes no outstanding slot. A concurrent
            // system lookup for this same candidate may still finish later.
            remember(device)
            current = current.copy(missed = current.missed + 1)
            considerFallback(candidate)
            return
        }
        late.remove(device)
        val timeout = Runnable {
            guarded {
                val expired = pending.remove(device) ?: return@guarded
                remember(device)
                current = current.copy(timedOut = current.timedOut + 1)
                considerFallback(expired.candidate)
                schedule()
            }
        }
        pending[device] = Probe(candidate, timeout)
        main.postDelayed(timeout, SDP_TIMEOUT_MS)
    }

    private fun remember(device: BluetoothDevice) {
        late.remove(device)
        if (late.size >= MAX_NEARBY * 2) late.remove(late.first())
        late.add(device)
    }

    @Suppress("DEPRECATION")
    private fun result(intent: Intent) {
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        if (leAddress(device)) return
        val probe = pending.remove(device)
        if (probe == null && device !in late) return
        if (probe != null) main.removeCallbacks(probe.timeout)
        val services = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID).orEmpty()
        if (services.any { it == target }) {
            current = current.copy(matched = true, late = probe == null)
            if (pausedForReverse) {
                // Consume this device's lookup only. Keep all other replies and
                // candidates in case the socket fails before the reverse window ends.
                late.remove(device)
                nearby.remove(device)
                if (fallback?.device == device) fallback = null
                reverseMatches.add(device)
                schedule()
            } else choose(device)
        } else if (probe != null) {
            // Android can deliver a stale or empty cache while real SDP is
            // still queued. Accept only an exact later match for this device.
            remember(device)
            current = current.copy(missed = current.missed + 1)
            considerFallback(probe.candidate, previous != null && services.any { it == previous })
            schedule()
        }
    }

    private fun considerFallback(candidate: Candidate, confirmedPrevious: Boolean = false) {
        if (!confirmedPrevious && candidate.hint < Hint.CURRENT) return
        val old = fallback
        if (old == null && !pausedForReverse) main.postDelayed(useFallback, FALLBACK_MS)
        if (old == null || priority.compare(candidate, old) > 0) fallback = candidate
    }

    private val useFallback = Runnable {
        guarded {
            val device = fallback?.device ?: return@guarded
            current = current.copy(reused = true)
            choose(device)
        }
    }

    private fun choose(device: BluetoothDevice) {
        chosen = device
        stopSearch()
        schedule()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = guarded {
            if (chosen != null || (pausedForReverse && intent.action != BluetoothDevice.ACTION_UUID)) return@guarded
            when (intent.action) {
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> if (ownInquiry && !sawStart) {
                    sawStart = true
                    pendingCancel = false
                    current = current.copy(started = current.started + 1)
                    // Queued inquiry can start late. Grant time for a full
                    // scan without letting repeated global events extend it.
                    main.removeCallbacks(inquiryTimeout)
                    val start = minOf(SystemClock.uptimeMillis(), requestedAt + START_GRACE_MS)
                    main.postAtTime(inquiryTimeout, start + INQUIRY_MS)
                }
                BluetoothDevice.ACTION_FOUND -> found(intent)
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (!adapter.isDiscovering) {
                    if (pendingCancel && ownInquiry && !sawStart && !sawFound) {
                        pendingCancel = false
                        return@guarded
                    }
                    pendingCancel = false
                    if (ownInquiry) finishInquiry(cancel = false)
                    else if (waiting) {
                        main.removeCallbacks(step)
                        advance()
                    }
                }
                BluetoothDevice.ACTION_UUID -> result(intent)
            }
        }
    }

    private fun stopSearch() {
        main.removeCallbacks(step)
        main.removeCallbacks(inquiryTimeout)
        main.removeCallbacks(useFallback)
        pending.values.forEach { main.removeCallbacks(it.timeout) }
        pending.clear()
        late.clear()
        reverseMatches.clear()
        deferred.clear()
        nearby.clear()
        fallback = null
        if (ownInquiry) runCatching { adapter.cancelDiscovery() }
        ownInquiry = false
        sawFound = false
        pendingCancel = false
    }

    override fun close() {
        if (closed) return
        closed = true
        stopSearch()
        if (registered) context.unregisterReceiver(receiver)
        registered = false
    }
}
