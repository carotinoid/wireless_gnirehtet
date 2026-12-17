package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executors

// The service UUID lets Android filter scans in hardware. The service data
// contains only the dynamic LE PSM. Discovery never authenticates the peer.
internal object CodedDiscovery {
    fun parameters(interval: Int = AdvertisingSetParameters.INTERVAL_MEDIUM) = AdvertisingSetParameters.Builder()
        .setLegacyMode(false).setConnectable(true).setScannable(false)
        .setPrimaryPhy(PHY_LE_CODED).setSecondaryPhy(PHY_LE_CODED)
        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
        .setInterval(interval).build()

    fun data(service: ParcelUuid, psm: Int): AdvertiseData {
        require(psm in 0x80..0xff)
        return AdvertiseData.Builder().addServiceUuid(service)
            .addServiceData(service, byteArrayOf(psm.toByte())).build()
    }

    fun settings() = ScanSettings.Builder().setLegacy(false).setPhy(PHY_LE_CODED)
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

    fun channel(service: ParcelUuid, result: ScanResult): Int? {
        if (result.isLegacy || !result.isConnectable || result.dataStatus != ScanResult.DATA_COMPLETE ||
            result.primaryPhy != PHY_LE_CODED || result.secondaryPhy != PHY_LE_CODED) return null
        val record = result.scanRecord ?: return null
        if (service !in record.serviceUuids.orEmpty()) return null
        val value = record.getServiceData(service)?.singleOrNull() ?: return null
        return (value.toInt() and 255).takeIf { it >= 0x80 }
    }
}

// Android requires advertising to be disabled before a parameter change.
// Reuse the set, its service data and the listening socket throughout.
@SuppressLint("MissingPermission")
internal class CodedAdvertiser(
    private val main: Handler,
    private val fail: (Fault, Exception?) -> Unit
) : AdvertisingSetCallback(), Closeable {
    private enum class State { IDLE, STARTING, ACTIVE, DISABLING, UPDATING, ENABLING, CLOSED }
    private var state = State.IDLE
    private var radio: BluetoothLeAdvertiser? = null
    private var current: AdvertisingSet? = null
    private var desired = AdvertisingSetParameters.INTERVAL_MEDIUM
    private var submitted = desired
    private val timeout = Runnable { failed() }

    fun start(advertiser: BluetoothLeAdvertiser, data: AdvertiseData) {
        if (state != State.IDLE) return
        radio = advertiser
        submitted = desired
        request(State.STARTING) {
            advertiser.startAdvertisingSet(CodedDiscovery.parameters(submitted), data,
                null, null, null, this, main)
        }
    }

    fun setStandby(fast: Boolean) {
        if (state == State.CLOSED) return
        desired = if (fast) AdvertisingSetParameters.INTERVAL_LOW else AdvertisingSetParameters.INTERVAL_HIGH
        if (state == State.ACTIVE) active()
    }

    private fun request(next: State, action: () -> Unit) {
        state = next
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 10_000)
        try {
            action()
        } catch (e: Exception) {
            failed(e)
        }
    }

    private fun active() {
        main.removeCallbacks(timeout)
        state = State.ACTIVE
        if (desired != submitted) request(State.DISABLING) {
            checkNotNull(current).enableAdvertising(false, 0, 0)
        }
    }

    // Coalesce changes received while a command was in flight. A controller
    // can also disable the set on an LE connection before B opens our CoC.
    private fun disabled(set: AdvertisingSet) {
        if (desired != submitted) {
            submitted = desired
            request(State.UPDATING) { set.setAdvertisingParameters(CodedDiscovery.parameters(submitted)) }
        } else request(State.ENABLING) { set.enableAdvertising(true, 0, 0) }
    }

    override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
        if (state != State.STARTING) return
        if (status != ADVERTISE_SUCCESS || set == null) return failed()
        current = set
        active()
    }

    override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
        if (set == null || set !== current) return
        if (enable && state != State.ENABLING) return
        if (!enable && state != State.DISABLING && state != State.ACTIVE) return
        if (status != ADVERTISE_SUCCESS) return failed()
        if (enable) active() else disabled(set)
    }

    override fun onAdvertisingParametersUpdated(set: AdvertisingSet?, txPower: Int, status: Int) {
        if (set == null || set !== current || state != State.UPDATING) return
        if (status != ADVERTISE_SUCCESS) return failed()
        disabled(set)
    }

    override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
        if (state == State.STARTING || (set != null && set === current)) failed()
    }

    private fun failed(error: Exception? = null) {
        if (state == State.CLOSED) return
        close()
        fail(if (error is SecurityException) Fault.BT_PERMISSION else Fault.BT_ADVERTISE, error)
    }

    override fun close() {
        state = State.CLOSED
        main.removeCallbacks(timeout)
        current = null
        val advertiser = radio ?: return
        radio = null
        runCatching { advertiser.stopAdvertisingSet(this) }
    }
}

// B keeps GATT open to control and observe the PHY of the same LE connection
// used by the L2CAP channel. No user traffic is sent via GATT. Both endpoints
// use unbonded sockets. BluetoothProtocol authenticates and encrypts the stream.
@SuppressLint("MissingPermission")
internal class CodedLink(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    serviceId: UUID,
    private val progress: () -> Unit,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val service = ParcelUuid(serviceId)
    private var closed = false
    private val advertising = CodedAdvertiser(main, fail)
    private var scanner: BluetoothLeScanner? = null
    private val scans = Executors.newSingleThreadExecutor()
    private var gatt: BluetoothGatt? = null
    private var psm = 0
    private var confirmed = false
    private var policy: CodedPolicy? = null
    private var provider: CodedProviderPhy? = null
    private var active = false
    private var hint: ((Int) -> Boolean)? = null
    private var event: ((LogEvent) -> Unit)? = null
    private var nextPoll = 0L
    private var nextPriority = 0L
    private var lastRssiAt = 0L
    private var pendingRssi: Int? = null
    private var readingRssi = false
    private var nextRssi = 0L
    private var rssiFailures = 0
    private var phyReadRetries = 0
    private var waitingMtu = false
    var stats = CodedStats()
        private set
    private val connector = BluetoothConnector(main, { socket ->
        stats = stats.copy(
            tx = runCatching { socket.maxTransmitPacketSize }.getOrNull()?.takeIf { it > 0 },
            rx = runCatching { socket.maxReceivePacketSize }.getOrNull()?.takeIf { it > 0 })
        if (host) {
            advertising.close()
            // The source of a hint can only target this authenticated socket.
            // Register the optional GATT server lazily on the first hint.
            socket.remoteDevice?.let { device ->
                provider = CodedProviderPhy(context, main, device) { coding, success ->
                    if (success) requested(coding, CodingReason.PEER) else limited()
                }
            }
            progress()
        }
        ready(socket)
    }, fail)

    private fun report(fault: Fault, error: Exception) =
        fail(if (error is SecurityException) Fault.BT_PERMISSION else fault, error)

    private fun guarded(fault: Fault, action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (e: Exception) {
            report(fault, e)
        }
    }

    fun setStandby(fast: Boolean) {
        if (host && !closed) advertising.setStandby(fast)
    }

    // Main thread only. Standby listeners, probes and unauthenticated peers
    // never get to change scheduling or run periodic signal checks.
    fun activate(coordinated: Boolean, send: (Int) -> Boolean, log: (LogEvent) -> Unit) {
        if (closed || active) return
        active = true
        event = log
        stats = stats.copy(coordinated = coordinated)
        if (stats.failed) log(LogEvent.CODED_FALLBACK)
        if (coordinated && !host && confirmed) {
            hint = send
            policy?.coding?.let { if (!send(it)) limited() }
        }
    }

    // The sole stream reader delivers hints after the activation callback has
    // been queued on this handler. Never run Android calls on the I/O worker.
    fun peerCoding(coding: Int) {
        main.post {
            if (!closed && host && active && stats.coordinated) {
                provider?.request(coding) ?: limited()
            }
        }
    }

    private fun limited() {
        if (closed || stats.failed) return
        stats = stats.copy(failed = true)
        event?.invoke(LogEvent.CODED_FALLBACK)
    }

    private fun requested(coding: Int, reason: CodingReason) {
        if (closed || stats.coding == coding) return
        val changed = stats.coding != null
        stats = stats.copy(coding = coding, reason = reason,
            changes = stats.changes + if (changed) 1 else 0)
        event?.invoke(LogEvent.CODED_TUNING)
    }

    private fun prefer(link: BluetoothGatt, selection: CodedPolicy) {
        val option = if (selection.coding == 2) PHY_OPTION_S2 else PHY_OPTION_S8
        link.setPreferredPhy(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, option)
        requested(selection.coding, selection.reason)
    }

    // ATT MTU and CoC SDU size are distinct. Some Android stacks request a
    // longer LL data length during the exchange. Never gate CoC on this.
    private val mtuTimeout = Runnable { waitingMtu = false; limited() }
    private fun exchangeMtu(link: BluetoothGatt) {
        waitingMtu = true
        main.postDelayed(mtuTimeout, 4_000)
        if (!runCatching { link.requestMtu(247) }.getOrDefault(false)) {
            main.removeCallbacks(mtuTimeout)
            mtuTimeout.run()
        }
    }

    // A single missed sample can recover at the next check. Back off repeated
    // failures without slowing traffic checks or the return to balanced priority.
    private fun missedRssi() {
        readingRssi = false
        rssiFailures = minOf(4, rssiFailures + 1)
        if (rssiFailures >= 2) {
            val delay = (rssiFailures - 1) * 10_000L
            nextRssi = SystemClock.elapsedRealtime() + delay
        }
    }

    private val rssiTimeout = Runnable { missedRssi() }

    fun tune(now: Long, traffic: TrafficSample) {
        val link = gatt ?: return
        val selection = policy ?: return
        if (!active || !confirmed || closed || now < nextPoll) return
        // checkQuality may also be called in bursts by the DNS or VPN paths.
        nextPoll = now + 4_000
        val fresh = pendingRssi?.takeIf { now - lastRssiAt in 0..10_000L }
        pendingRssi = null
        if (now - lastRssiAt > 15_000) stats = stats.copy(rssi = null)
        val previous = selection.coding
        selection.update(now, fresh, traffic)
        if (selection.coding != previous) {
            // Each controller chooses the coding for its own transmitter.
            // A may still benefit if B's local preference was rejected.
            if (hint?.invoke(selection.coding) == false) limited()
            try {
                prefer(link, selection)
            } catch (_: RuntimeException) {
                limited()
            }
        }
        val high = selection.high && stats.coding == 2
        if ((stats.high ?: false) != high && now >= nextPriority) {
            val priority = if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            if (runCatching { link.requestConnectionPriority(priority) }.getOrDefault(false)) {
                stats = stats.copy(high = high)
            } else {
                limited()
                nextPriority = now + 30_000
            }
        }
        if (!waitingMtu && !readingRssi && now >= nextRssi) {
            readingRssi = true
            main.postDelayed(rssiTimeout, 4_000)
            if (!runCatching { link.readRemoteRssi() }.getOrDefault(false)) {
                main.removeCallbacks(rssiTimeout)
                missedRssi()
            }
        }
    }

    fun start() {
        if (closed) return
        if (host) {
            connector.listen(adapter::listenUsingInsecureL2capChannel) { channel ->
                guarded(Fault.BT_ADVERTISE) {
                    val radio = checkNotNull(adapter.bluetoothLeAdvertiser)
                    advertising.start(radio, CodedDiscovery.data(service, channel))
                }
            }
        } else guarded(Fault.BT_SCAN) {
            val radio = checkNotNull(adapter.bluetoothLeScanner)
            scanner = radio
            val filter = ScanFilter.Builder().setServiceUuid(service).build()
            // Android may wait for scanner registration. Serialize start/stop
            // off the main thread, even when cancelled during registration.
            scans.execute {
                try {
                    radio.startScan(listOf(filter), CodedDiscovery.settings(), discovery)
                } catch (e: Exception) {
                    main.post { if (scanner != null) report(Fault.BT_SCAN, e) }
                }
            }
        }
    }

    private val discovery = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (scanner != null) fail(Fault.BT_SCAN, null)
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanner == null) return
            psm = CodedDiscovery.channel(service, result) ?: return
            val signal = result.rssi.takeIf { it in -127..-1 }
            policy = CodedPolicy(signal)
            stats = stats.copy(rssi = signal)
            lastRssiAt = SystemClock.elapsedRealtime()
            stopScan()
            progress()
            guarded(Fault.BT_CONNECT) {
                gatt = checkNotNull(result.device.connectGatt(context, false, observer,
                    TRANSPORT_LE, PHY_LE_CODED_MASK, main))
            }
        }
    }

    private fun stopScan() {
        val radio = scanner ?: return
        scanner = null
        scans.execute { runCatching { radio.stopScan(discovery) } }
    }

    private val readPhy = Runnable { guarded(Fault.BT_PHY) { gatt?.readPhy() } }
    private val phyTimeout = Runnable { fail(Fault.BT_PHY, null) }
    private val observer = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            if (link !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail(if (confirmed) Fault.BT_LOST else Fault.BT_CONNECT, null)
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !confirmed &&
                !main.hasCallbacks(phyTimeout)) guarded(Fault.BT_PHY) {
                // Read back the actual PHY even if the controller never
                // reports an update when already using LE Coded.
                main.postDelayed(phyTimeout, 10_000)
                main.postDelayed(readPhy, 2000)
                // A stack may support Coded but reject the optional coding
                // preference. Still require the scheduled two-way PHY read.
                fun tryPreference(selection: CodedPolicy): Boolean = try {
                    prefer(link, selection)
                    true
                } catch (e: SecurityException) {
                    throw e
                } catch (_: RuntimeException) {
                    limited()
                    false
                }
                val selection = checkNotNull(policy)
                if (!tryPreference(selection) && selection.coding == 2) {
                    policy = CodedPolicy(null).also { tryPreference(it) }
                }
            }
        }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) {
            if (link !== gatt || !confirmed) return
            waitingMtu = false
            main.removeCallbacks(mtuTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS && mtu in 23..517) stats = stats.copy(mtu = mtu)
            else limited()
        }

        override fun onReadRemoteRssi(link: BluetoothGatt, rssi: Int, status: Int) {
            if (link !== gatt || !readingRssi) return
            readingRssi = false
            main.removeCallbacks(rssiTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS && rssi in -127..-1) {
                rssiFailures = 0
                pendingRssi = rssi
                lastRssiAt = SystemClock.elapsedRealtime()
                stats = stats.copy(rssi = rssi)
            } else missedRssi()
        }

        override fun onPhyUpdate(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt) return
            val coded = status == BluetoothGatt.GATT_SUCCESS && txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED
            if (confirmed && status != BluetoothGatt.GATT_SUCCESS) {
                // A rejected preference does not establish that Coded was lost.
                limited()
                runCatching { link.readPhy() }
            } else if (confirmed && !coded) fail(Fault.BT_PHY, null)
            else if (coded && main.hasCallbacks(readPhy)) {
                main.removeCallbacks(readPhy)
                readPhy.run()
            }
        }

        override fun onPhyRead(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt) return
            if (confirmed) {
                if (status == BluetoothGatt.GATT_SUCCESS && (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED)) {
                    fail(Fault.BT_PHY, null)
                }
                return
            }
            if (!main.hasCallbacks(phyTimeout)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (phyReadRetries++ == 0) {
                    main.removeCallbacks(readPhy)
                    main.postDelayed(readPhy, 1_500)
                    return
                }
                main.removeCallbacks(phyTimeout)
                main.removeCallbacks(readPhy)
                fail(Fault.BT_PHY, null)
                return
            }
            main.removeCallbacks(phyTimeout)
            main.removeCallbacks(readPhy)
            if (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                fail(Fault.BT_PHY, null)
                return
            }
            confirmed = true
            exchangeMtu(link)
            connector.connect { link.device.createInsecureL2capChannel(psm) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        event = null
        hint = null
        provider?.close()
        provider = null
        connector.close()
        advertising.close()
        stopScan()
        scans.shutdown()
        main.removeCallbacks(readPhy)
        main.removeCallbacks(phyTimeout)
        main.removeCallbacks(mtuTimeout)
        main.removeCallbacks(rssiTimeout)
        val link = gatt ?: return
        gatt = null
        if (stats.high == true) runCatching { link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
        runCatching { link.disconnect() }
        runCatching { link.close() }
    }
}
