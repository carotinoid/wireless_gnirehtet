package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executors

// The service UUID lets Android filter scans in hardware. The service data
// contains only the dynamic LE PSM. Discovery never authenticates the peer.
internal object CodedDiscovery {
    fun parameters() = AdvertisingSetParameters.Builder()
        .setLegacyMode(false).setConnectable(true).setScannable(false)
        .setPrimaryPhy(PHY_LE_CODED).setSecondaryPhy(PHY_LE_CODED)
        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
        .setInterval(AdvertisingSetParameters.INTERVAL_LOW).build()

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
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private val scans = Executors.newSingleThreadExecutor()
    private var gatt: BluetoothGatt? = null
    private var remote: BluetoothDevice? = null
    private var psm = 0
    private var gattRetries = 0
    private var confirmed = false
    private var coding = PHY_OPTION_S2
    private val connector = BluetoothConnector(main, { socket ->
        if (host) {
            stopAdvertising()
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

    fun start() {
        if (closed) return
        if (host) {
            connector.listen(adapter::listenUsingInsecureL2capChannel) { channel ->
                guarded(Fault.BT_ADVERTISE) {
                    val radio = checkNotNull(adapter.bluetoothLeAdvertiser)
                    advertiser = radio
                    main.postDelayed(advertisingTimeout, 10_000)
                    radio.startAdvertisingSet(CodedDiscovery.parameters(), CodedDiscovery.data(service, channel),
                        null, null, null, advertising, main)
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

    private val advertisingTimeout = Runnable { fail(Fault.BT_ADVERTISE, null) }
    private val advertising = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            main.removeCallbacks(advertisingTimeout)
            if (advertiser == null) return
            if (status != ADVERTISE_SUCCESS || set == null) fail(Fault.BT_ADVERTISE, null)
        }

        override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
            if (advertiser == null) return
            main.removeCallbacks(advertisingTimeout)
            if (status != ADVERTISE_SUCCESS || set == null) fail(Fault.BT_ADVERTISE, null)
            else if (!enable) guarded(Fault.BT_ADVERTISE) {
                // An LE connection alone does not mean B opened our channel.
                main.postDelayed(advertisingTimeout, 10_000)
                set.enableAdvertising(true, 0, 0)
            }
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            if (advertiser != null) fail(Fault.BT_ADVERTISE, null)
        }
    }

    private fun stopAdvertising() {
        main.removeCallbacks(advertisingTimeout)
        val radio = advertiser ?: return
        advertiser = null
        runCatching { radio.stopAdvertisingSet(advertising) }
    }

    private val discovery = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (scanner != null) fail(Fault.BT_SCAN, null)
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanner == null) return
            psm = CodedDiscovery.channel(service, result) ?: return
            remote = result.device
            stopScan()
            progress()
            connectGatt(result.device)
        }
    }

    private fun connectGatt(device: BluetoothDevice): Unit = guarded(Fault.BT_CONNECT) {
        gatt = checkNotNull(device.connectGatt(context, false, observer,
            TRANSPORT_LE, PHY_LE_CODED_MASK, main))
    }

    private val retryGatt = Runnable {
        val device = remote ?: return@Runnable
        if (!closed && !confirmed) connectGatt(device)
    }

    private fun stopScan() {
        val radio = scanner ?: return
        scanner = null
        scans.execute { runCatching { radio.stopScan(discovery) } }
    }

    private val readPhy = Runnable { guarded(Fault.BT_PHY) { gatt?.readPhy() } }
    private val phyTimeout = Runnable { fail(Fault.BT_PHY, null) }
    private val pollRssi = object : Runnable {
        override fun run() {
            if (closed || !confirmed) return
            runCatching { gatt?.readRemoteRssi() }
            main.postDelayed(this, 5_000)
        }
    }
    private val observer = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            if (link !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!confirmed && gattRetries < 2 && remote != null) {
                    gattRetries++
                    gatt = null
                    main.removeCallbacks(readPhy)
                    main.removeCallbacks(phyTimeout)
                    runCatching { link.close() }
                    main.postDelayed(retryGatt, 600)
                } else {
                    fail(if (confirmed) Fault.BT_LOST else Fault.BT_CONNECT, null)
                }
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !confirmed &&
                !main.hasCallbacks(phyTimeout)) guarded(Fault.BT_PHY) {
                // Read back the actual PHY even if the controller never
                // reports an update when already using LE Coded.
                main.postDelayed(phyTimeout, 10_000)
                main.postDelayed(readPhy, 500)
                coding = PHY_OPTION_S2
                link.setPreferredPhy(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, coding)
            }
        }

        override fun onPhyUpdate(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (confirmed) guarded(Fault.BT_PHY) { link.readPhy() }
                return
            }
            val coded = txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED
            if (confirmed && !coded) fail(Fault.BT_PHY, null)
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
            main.removeCallbacks(readPhy)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                main.postDelayed(readPhy, 500)
                return
            }
            main.removeCallbacks(phyTimeout)
            if (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                fail(Fault.BT_PHY, null)
                return
            }
            confirmed = true
            link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            main.postDelayed(pollRssi, 5_000)
            connector.connect { link.device.createInsecureL2capChannel(psm) }
        }

        override fun onReadRemoteRssi(link: BluetoothGatt, rssi: Int, status: Int) {
            if (link !== gatt || !confirmed || status != BluetoothGatt.GATT_SUCCESS) return
            val next = when {
                coding == PHY_OPTION_S2 && rssi <= -82 -> PHY_OPTION_S8
                coding == PHY_OPTION_S8 && rssi >= -74 -> PHY_OPTION_S2
                else -> return
            }
            coding = next
            runCatching { link.setPreferredPhy(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, next) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        connector.close()
        stopAdvertising()
        stopScan()
        scans.shutdown()
        main.removeCallbacks(retryGatt)
        main.removeCallbacks(readPhy)
        main.removeCallbacks(phyTimeout)
        main.removeCallbacks(pollRssi)
        val link = gatt ?: return
        gatt = null
        runCatching { link.disconnect() }
        runCatching { link.close() }
    }
}
