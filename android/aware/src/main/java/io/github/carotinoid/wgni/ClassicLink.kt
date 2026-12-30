package io.github.carotinoid.wgni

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
    private var inquiry: ClassicInquiry? = null
    private var saved = ClassicStats()
    private var signals = ClassicStats(host = host)
    private var outgoing: BluetoothConnector? = null
    private var reverseListener: BluetoothConnector? = null
    private var firstFailure: BluetoothDevice? = null
    private var knownOnly = false
    private var fallbackScan = false
    private var firstWindow = true
    private var nextReverse = 0L
    private var connector = newConnector()

    // The forward RFCOMM connector belongs to exactly one attempt. A failed
    // saved address must not leave a closed connector for the SDP result.
    private fun newConnector() = BluetoothConnector(main, { complete(it, false) }, ::onConnectorFailure)

    private fun onConnectorFailure(fault: Fault, error: Exception?) {
        if (host) failed(fault, error) else dialFailed(provider, fault, error)
    }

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

    fun assist(code: String, budget: ScanWindow? = null) {
        if (started || closed || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return
        reverseId = BluetoothProtocol.reverseId(code)
        helper = ClassicBeacon(context, main, host, BluetoothProtocol.beaconId(code),
            ::beaconFound, ::beaconStatus, if (host) null else budget)
    }

    fun setStandby(value: Boolean) {
        fast = value
        if (started && signals.listening) helper?.setFast(value)
    }

    // A stored target gets a single direct attempt followed by discovery.
    // An authenticated WG03 peer instead has a dedicated recovery deadline.
    fun start(resume: BluetoothDevice?, fallbackToScan: Boolean = false, retryResume: Boolean = false) {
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
                fallbackScan = fallbackToScan
                knownOnly = !fallbackScan && !retryResume
                if (fallbackScan) signals = signals.copy(remembered = true)
                else saved = saved.copy(reused = true)
                dial(resume)
            }
            else -> beginDiscovery()
        }
    }

    private fun beginDiscovery() {
        helper?.start()
        search()
        // Allow the forward inquiry to finish first. No prompt is launched
        // from this service, including when running on a standby path.
        if (!closed && helper != null) main.postDelayed(offerReverse, FORWARD_MS)
    }

    private fun beaconStatus(event: String) {
        if (closed) return
        when (event) {
            "scanning" -> signals = signals.copy(bleScanning = true)
            "advertising" -> {
                signals = signals.copy(bleAdvertising = true)
                if (!host && reverseListener != null && outgoing == null) {
                    // A matching SDP record can start a dial, but only a connected
                    // socket can win. Keep the original reverse deadline throughout.
                    inquiry?.pauseForReverse()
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
            main.removeCallbacks(endReverse)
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
        main.removeCallbacks(endReverse)
        if (closed || provider != null || outgoing != null) return
        if (signals.dials >= MAX_DIALS) return failed(Fault.BT_CONNECT, null)
        resumeSearch()
    }

    private fun resumeSearch() {
        val engine = inquiry
        if (engine != null && !engine.pausedForReverse) return
        main.removeCallbacks(offerReverse)
        if (engine == null) search() else engine.resumeAfterReverse()
        if (!closed) main.postDelayed(offerReverse, FORWARD_MS)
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
            if (inquiry?.pausedForReverse != true) stopSearch()
            dial(device)
        }, { fault, error ->
            stopSearch()
            if (host) {
                if (outgoing == null) main.removeCallbacks(endReverse)
            } else if (reverseListener == null) {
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
            if (inquiry?.pausedForReverse != true) stopReverseListener()
            // A saved address can be stale. Keep other helpers until RFCOMM
            // really opens, and leave the UI in discovery on a failed hint.
            if (!fallbackScan) progress()
        }
        val id = if (host) requireNotNull(reverseId) else service
        // A reverse dial must not replace A's pending forward listener.
        val client = if (host) BluetoothConnector(main, { complete(it, true) }, { fault, error ->
            dialFailed(device, fault, error)
        }) else connector
        outgoing = client
        if (!knownOnly) main.postDelayed(dialTimeout, if (fallbackScan) 8_000 else 12_000)
        client.connect { device.createInsecureRfcommSocketToServiceRecord(id) }
    }

    private val dialTimeout = Runnable { dialFailed(provider, Fault.BT_CONNECT, null) }

    private fun cancelDial() {
        main.removeCallbacks(dialTimeout)
        outgoing?.close()
        outgoing = null
    }

    private fun dialFailed(device: BluetoothDevice?, issue: Fault, error: Exception?) {
        cancelDial()
        if (host) {
            if (inquiry == null) main.removeCallbacks(endReverse)
            return
        }
        if (closed) return
        provider = null
        if (knownOnly || issue != Fault.BT_CONNECT) return failed(issue, error)
        if (signals.dials >= MAX_DIALS) {
            // The final outbound attempt cannot take away a pending inbound accept.
            if (reverseListener == null) failed(issue, error)
            return
        }
        connector = newConnector()
        val engine = inquiry
        if (engine?.pausedForReverse == true) {
            if (reverseListener != null) engine.forwardDialFailed() else resumeSearch()
            return
        }
        if (fallbackScan) {
            // A stored address may be stale. Search from scratch, allowing
            // the same phone to answer a fresh service lookup.
            fallbackScan = false
        } else {
            firstFailure = if (saved.matched || (saved.reused && signals.dials == 1)) null else device
        }
        beginDiscovery()
    }

    private fun complete(socket: BluetoothSocket, reverse: Boolean) {
        if (closed) {
            runCatching { socket.close() }
            return
        }
        if (!host && reverse) provider = socket.remoteDevice
        signals = signals.copy(reverse = reverse)
        val reportProgress = host || fallbackScan || (reverse && outgoing == null)
        // The winning connector has handed off its socket. Closing everything
        // else also invalidates callbacks posted by a losing connection.
        close()
        if (reportProgress) progress()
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
        const val MAX_DIALS = 3
        const val FORWARD_MS = 14_000L
        const val REVERSE_MS = 24_000L
    }
}
