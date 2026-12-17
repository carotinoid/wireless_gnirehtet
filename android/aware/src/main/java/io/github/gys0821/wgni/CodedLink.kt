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
    fun parameters(interval: Int = AdvertisingSetParameters.INTERVAL_LOW) = AdvertisingSetParameters.Builder()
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
    private var desired = AdvertisingSetParameters.INTERVAL_LOW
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
    private val policy = CodedPolicy()
    private var reconnect: Runnable? = null
    private var phyReads = 0
    private var provider: CodedProviderPhy? = null
    private var active = false
    private var event: ((LogEvent) -> Unit)? = null
    private var lastRssiAt = 0L
    private var readingRssi = false
    var stats = CodedStats()
        private set
    private val connector = BluetoothConnector(main, { socket ->
        stats = stats.copy(
            tx = runCatching { socket.maxTransmitPacketSize }.getOrNull()?.takeIf { it > 0 },
            rx = runCatching { socket.maxReceivePacketSize }.getOrNull()?.takeIf { it > 0 })
        if (host) {
            advertising.close()
            // Bind A's preference to this CoC peer. Wait for authentication
            // and activation before registering the optional GATT server.
            socket.remoteDevice?.let { device ->
                provider = CodedProviderPhy(context, main, device) { coding, success ->
                    if (success) requested(coding) else limited()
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
        // A can set its own transmitter even with an older B that never
        // sends hints. Only negotiated peers may receive a control byte.
        if (host) provider?.request(CodedPolicy.CODING)
        else if (coordinated && confirmed && !send(CodedPolicy.CODING)) limited()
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

    private fun requested(coding: Int) {
        if (closed || stats.coding == coding) return
        stats = stats.copy(coding = coding, reason = CodingReason.RANGE)
        event?.invoke(LogEvent.CODED_TUNING)
    }

    private fun prefer(link: BluetoothGatt) {
        try {
            link.setPreferredPhy(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8)
            requested(CodedPolicy.CODING)
        } catch (e: SecurityException) {
            throw e
        } catch (_: RuntimeException) {
            // An optional S=8 preference can be unsupported on a Coded link.
            limited()
        }
    }

    private val rssiTimeout = Runnable {
        readingRssi = false
        policy.signalRead(SystemClock.elapsedRealtime(), false)
    }

    fun tune(now: Long, traffic: TrafficSample) {
        val link = gatt ?: return
        if (!active || !confirmed || closed) return
        if (now - lastRssiAt > 15_000) stats = stats.copy(rssi = null)
        if (readingRssi || !policy.pollSignal(now, traffic)) return
        readingRssi = true
        main.postDelayed(rssiTimeout, 4_000)
        if (!runCatching { link.readRemoteRssi() }.getOrDefault(false)) {
            main.removeCallbacks(rssiTimeout)
            rssiTimeout.run()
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
            stats = stats.copy(rssi = signal)
            lastRssiAt = SystemClock.elapsedRealtime()
            stopScan()
            progress()
            connect(result.device)
        }
    }

    private fun stopScan() {
        val radio = scanner ?: return
        scanner = null
        scans.execute { runCatching { radio.stopScan(discovery) } }
    }

    private fun connect(device: BluetoothDevice) = guarded(Fault.BT_CONNECT) {
        reconnect = null
        phyReads = 0
        gatt = checkNotNull(device.connectGatt(context, false, observer,
            TRANSPORT_LE, PHY_LE_CODED_MASK, main))
    }

    // Retry one lost or unsuccessful read inside the original 10 s window.
    // No socket or application data until both directions are confirmed.
    private val readPhy: Runnable = object : Runnable {
        override fun run() {
            val link = gatt ?: return
            if (!main.hasCallbacks(phyTimeout) || confirmed) return
            if (++phyReads == 1) main.postDelayed(this, 3_000)
            try {
                link.readPhy()
            } catch (e: SecurityException) {
                stopPhyCheck()
                report(Fault.BT_PHY, e)
            } catch (e: RuntimeException) {
                retryRead(e)
            }
        }
    }

    private val phyTimeout = Runnable {
        main.removeCallbacks(readPhy)
        fail(Fault.BT_PHY, null)
    }

    private fun stopPhyCheck() {
        main.removeCallbacks(readPhy)
        main.removeCallbacks(phyTimeout)
    }

    private fun retryRead(error: Exception? = null) {
        main.removeCallbacks(readPhy)
        if (phyReads < 2) main.postDelayed(readPhy, 500)
        else {
            main.removeCallbacks(phyTimeout)
            fail(Fault.BT_PHY, error)
        }
    }

    private fun releaseGatt(link: BluetoothGatt) {
        gatt = null
        runCatching { link.disconnect() }
        runCatching { link.close() }
    }

    private val observer: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            if (link !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                stopPhyCheck()
                if (!confirmed && policy.retryConnection(status)) {
                    guarded(Fault.BT_CONNECT) {
                        val device = link.device
                        releaseGatt(link)
                        reconnect = Runnable { connect(device) }.also { main.postDelayed(it, CodedPolicy.RETRY_MS) }
                    }
                } else fail(if (confirmed) Fault.BT_LOST else Fault.BT_CONNECT, null)
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !confirmed &&
                !main.hasCallbacks(phyTimeout)) guarded(Fault.BT_PHY) {
                main.postDelayed(phyTimeout, 10_000)
                main.postDelayed(readPhy, 2_000)
                prefer(link)
            }
        }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) {
            // ATT does not carry the tunnel. Observe unsolicited changes only.
            if (link === gatt && confirmed && status == BluetoothGatt.GATT_SUCCESS && mtu in 23..517) {
                stats = stats.copy(mtu = mtu)
            }
        }

        override fun onReadRemoteRssi(link: BluetoothGatt, rssi: Int, status: Int) {
            if (link !== gatt || !readingRssi) return
            readingRssi = false
            main.removeCallbacks(rssiTimeout)
            val now = SystemClock.elapsedRealtime()
            val valid = status == BluetoothGatt.GATT_SUCCESS && rssi in -127..-1
            policy.signalRead(now, valid)
            if (valid) {
                lastRssiAt = now
                stats = stats.copy(rssi = rssi)
            }
        }

        override fun onPhyUpdate(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt) return
            val coded = status == BluetoothGatt.GATT_SUCCESS && txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED
            if (confirmed && status != BluetoothGatt.GATT_SUCCESS) {
                // A rejected preference does not establish that Coded was lost.
                limited()
                runCatching { link.readPhy() }
            } else if (confirmed && !coded) fail(Fault.BT_PHY, null)
            else if (coded && phyReads == 0 && main.hasCallbacks(readPhy)) {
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
            if (status != BluetoothGatt.GATT_SUCCESS) return retryRead()
            stopPhyCheck()
            if (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                fail(Fault.BT_PHY, null)
                return
            }
            confirmed = true
            connector.connect { link.device.createInsecureL2capChannel(psm) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        event = null
        provider?.close()
        provider = null
        connector.close()
        advertising.close()
        stopScan()
        scans.shutdown()
        reconnect?.let { main.removeCallbacks(it) }
        reconnect = null
        stopPhyCheck()
        main.removeCallbacks(rssiTimeout)
        gatt?.let(::releaseGatt)
    }
}
