package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable
import java.util.UUID

// A always owns the relay, B always owns the VPN. Either can be the RFCOMM
// client. Only Transfer authenticates the code and admits a sharing window.
// All state transitions, including cancellation, run on the main handler.
@SuppressLint("MissingPermission")
internal class ClassicLink(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val service: UUID,
    private val progress: () -> Unit,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private var started = false
    private var closed = false
    private var fast = false
    private var helper: ClassicBeacon? = null
    private var reverseId: UUID? = null
    private var scans: ScanWindow? = null
    private var inquiry: ClassicInquiry? = null
    private var saved = ClassicStats()
    private var signals = ClassicStats(host = host)
    private var outgoing: BluetoothConnector? = null
    private var reverseListener: BluetoothConnector? = null
    private var firstFailure: BluetoothDevice? = null
    private var knownOnly = false
    private var firstWindow = true
    private var reverseWindow = false
    private var nextReverse = 0L
    private val connector = BluetoothConnector(main, { complete(it, false) }, ::failed)

    var previousService: UUID? = null
    val usedPrevious get() = previousService != null && stats.reused && !signals.remembered
    var provider: BluetoothDevice? = null
        private set
    val stats: ClassicStats get() = (inquiry?.stats ?: saved).copy(
        host = host, listening = signals.listening, reverseScans = signals.reverseScans,
        reverseReady = signals.reverseReady, reverse = signals.reverse, dials = signals.dials,
        bleScanning = signals.bleScanning, bleAdvertising = signals.bleAdvertising,
        bleFound = signals.bleFound, bleFailed = signals.bleFailed, remembered = signals.remembered
    )

    fun assist(code: String, fixed: Boolean, budget: ScanWindow? = null) {
        if (started || closed || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return
        scans = budget
        reverseId = BluetoothProtocol.reverseId(code, fixed)
        helper = ClassicBeacon(context, main, host, BluetoothProtocol.beaconId(code, fixed),
            ::beaconFound, ::beaconStatus)
    }

    fun setStandby(value: Boolean) {
        fast = value
        if (started && signals.listening) helper?.setFast(value)
    }

    fun start(resume: BluetoothDevice?, remembered: BluetoothDevice? = null, retryResume: Boolean = false) {
        if (started || closed) return
        started = true
        when {
            host -> connector.listenClassic({
                adapter.listenUsingInsecureRfcommWithServiceRecord("WGNI", service)
            }) {
                signals = signals.copy(listening = true)
                helper?.setFast(fast)
                helper?.start()
            }
            resume != null -> {
                // LinkService gives a known WG03 peer its own short attempt.
                knownOnly = !retryResume
                saved = saved.copy(reused = true)
                dial(resume)
            }
            remembered != null && !runCatching { adapter.isDiscovering }.getOrDefault(true) -> {
                signals = signals.copy(remembered = true)
                dial(remembered)
            }
            else -> startReceiver()
        }
    }

    private fun startReceiver() {
        val now = SystemClock.elapsedRealtime()
        if (!signals.bleScanning) helper?.start(scan = (scans?.delay(now, helper = true) ?: 0L) == 0L)
        search()
        // Allow the forward inquiry to finish first. No prompt is launched
        // from this service, including when running on a standby path.
        if (!closed && helper != null) main.postDelayed(offerReverse, FORWARD_MS)
    }

    private fun beaconStatus(event: String) {
        if (closed) return
        when (event) {
            "scanning" -> {
                signals = signals.copy(bleScanning = true)
                scans?.started(SystemClock.elapsedRealtime())
            }
            "advertising" -> {
                signals = signals.copy(bleAdvertising = true)
                if (!host && reverseListener != null && outgoing == null) {
                    // Do not simultaneously dial each other. B keeps just
                    // the reverse socket open while A searches for it.
                    stopSearch()
                    reverseWindow = true
                    main.postDelayed(endReverse, REVERSE_MS)
                }
            }
            "advertiseFailed", "scanFailed" -> {
                signals = signals.copy(bleFailed = true)
                if (!host && event == "advertiseFailed") stopReverseListener()
            }
        }
    }

    private fun beaconFound(device: BluetoothDevice?) {
        if (closed) return
        signals = signals.copy(bleFound = true)
        if (outgoing != null) return
        if (host && inquiry == null) {
            // A remains a forward listener even if the optional scan fails.
            // No heavy inquiry while idle or on an unrelated advertisement.
            val now = SystemClock.uptimeMillis()
            if (!signals.listening || now < nextReverse || reverseId == null) return
            nextReverse = now + REVERSE_MS
            signals = signals.copy(reverseScans = signals.reverseScans + 1)
            main.postDelayed(endReverse, REVERSE_MS)
            search(device)
            return
        }
        if (device != null) inquiry?.hint(device)
    }

    private fun discoverable() = runCatching {
        adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
    }.getOrDefault(false)

    private val offerReverse: Runnable = Runnable {
        if (closed || host || reverseListener != null || outgoing != null || !discoverable()) return@Runnable
        val id = reverseId ?: return@Runnable
        // Give any in-flight SDP lookups from the first round a short grace.
        val current = stats
        if (firstWindow && (current.found > 0 || current.requests == 1 && current.finished == 0)) {
            firstWindow = false
            main.postDelayed(offerReverse, 5_000L)
        } else listenReverse(id)
    }

    private fun listenReverse(id: UUID) {
        if (closed || reverseListener != null || outgoing != null) return
        val listener = BluetoothConnector(main, { complete(it, true) }, { _, _ -> stopReverseListener() })
        reverseListener = listener
        listener.listenClassic({ adapter.listenUsingInsecureRfcommWithServiceRecord("WGNI", id) }) {
            if (!discoverable()) return@listenClassic stopReverseListener()
            signals = signals.copy(reverseReady = true)
            helper?.reverseReady()
        }
    }

    private fun stopReverseListener() {
        if (reverseListener == null) return
        reverseListener?.close()
        reverseListener = null
        helper?.stopReverse()
        if (!closed && provider == null && outgoing == null && (reverseWindow || inquiry == null)) {
            reverseWindow = false
            main.removeCallbacks(endReverse)
            main.removeCallbacks(offerReverse)
            search()
            main.postDelayed(offerReverse, FORWARD_MS)
        }
    }

    private val endReverse = Runnable {
        if (host) {
            stopSearch()
            cancelDial()
        } else stopReverseListener()
    }

    private fun search(hint: BluetoothDevice? = null) {
        if (closed || inquiry != null || outgoing != null) return
        val target = if (host) requireNotNull(reverseId) else service
        val engine = ClassicInquiry(context, main, target, previousService, saved, { device ->
            stopSearch()
            dial(device)
        }, { fault, error ->
            stopSearch()
            if (!host && reverseListener == null) {
                if (fault == Fault.BT_SCAN && helper != null && !signals.bleFailed && discoverable()) {
                    // A controller may reject inquiry and still allow accept.
                    listenReverse(requireNotNull(reverseId))
                } else failed(fault, error)
            }
        })
        inquiry = engine
        firstFailure?.let(engine::exclude)
        hint?.let(engine::hint)
        engine.start()
    }

    private fun stopSearch() {
        val engine = inquiry ?: return
        inquiry = null
        saved = engine.stats
        engine.close()
    }

    private fun dial(device: BluetoothDevice) {
        if (closed || outgoing != null) return
        signals = signals.copy(dials = signals.dials + 1)
        if (!host) {
            main.removeCallbacks(offerReverse)
            provider = device
            stopReverseListener()
            // A saved address can be stale. Keep other helpers until RFCOMM
            // really opens, and leave the UI in discovery on a failed hint.
            if (!tryingMemory) progress()
        }
        val id = if (host) requireNotNull(reverseId) else service
        val client = BluetoothConnector(main, { complete(it, host) }, { fault, error ->
            dialFailed(device, fault, error)
        })
        outgoing = client
        if (!knownOnly) main.postDelayed(dialTimeout, if (tryingMemory) 8_000 else 12_000)
        client.connect { device.createInsecureRfcommSocketToServiceRecord(id) }
    }

    private val tryingMemory get() = signals.remembered && signals.dials == 1
    private val dialTimeout = Runnable { dialFailed(provider, Fault.BT_CONNECT, null) }

    private fun cancelDial() {
        main.removeCallbacks(dialTimeout)
        outgoing?.close()
        outgoing = null
    }

    private fun dialFailed(device: BluetoothDevice?, issue: Fault, error: Exception?) {
        cancelDial()
        if (host || closed) return
        provider = null
        if (knownOnly || issue == Fault.BT_PERMISSION || signals.dials >= 3) return failed(issue, error)
        // Don't keep redialling a stale hint. A saved address that was
        // unreachable can still be rediscovered by a fresh Classic inquiry.
        firstFailure = if (tryingMemory || saved.matched || (saved.reused && signals.dials == 1)) null else device
        startReceiver()
    }

    private fun complete(socket: BluetoothSocket, reverse: Boolean) {
        if (closed) {
            runCatching { socket.close() }
            return
        }
        if (!host && reverse) provider = socket.remoteDevice
        signals = signals.copy(reverse = reverse)
        // The winning connector has handed off its socket. Closing everything
        // else also invalidates callbacks posted by a losing connection.
        close()
        if (host || reverse || tryingMemory) progress()
        ready(socket)
    }

    private fun failed(fault: Fault, error: Exception?) {
        if (closed) return
        close()
        fail(fault, error)
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(offerReverse)
        main.removeCallbacks(endReverse)
        stopSearch()
        cancelDial()
        stopReverseListener()
        connector.close()
        helper?.close()
    }

    private companion object {
        const val FORWARD_MS = 14_000L
        const val REVERSE_MS = 24_000L
    }
}
