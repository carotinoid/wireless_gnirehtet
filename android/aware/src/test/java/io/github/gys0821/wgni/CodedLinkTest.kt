package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [CodedLinkTest.Radio::class])
class CodedLinkTest {
    @Implements(BluetoothGatt::class)
    class Radio : ShadowBluetoothGatt() {
        var requested: List<Int>? = null
        var priority: Int? = null
        var reads = 0
        @Implementation fun setPreferredPhy(tx: Int, rx: Int, option: Int) {
            requested = listOf(tx, rx, option)
        }
        @Implementation override fun requestConnectionPriority(connectionPriority: Int): Boolean {
            priority = connectionPriority
            return super.requestConnectionPriority(connectionPriority)
        }
        var rssiReads = 0
        @Implementation fun readRemoteRssi(): Boolean {
            rssiReads++
            return true
        }
        @Implementation fun readPhy() { reads++ }
    }

    private val service = ParcelUuid(UUID.randomUUID())
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("02:00:00:00:00:01")
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val failures = mutableListOf<Fault>()
    private val channels = mutableListOf<BluetoothSocket>()

    private fun result(data: ByteArray, event: Int = 1, primary: Int = PHY_LE_CODED,
                       secondary: Int = PHY_LE_CODED, includeService: Boolean = true): ScanResult {
        // Bluetooth's 128-bit service UUID list and service data structures.
        val id = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(service.uuid.leastSignificantBits).putLong(service.uuid.mostSignificantBits).array()
        val services = if (includeService) byteArrayOf(17, 7) + id else byteArrayOf()
        val bytes = services + byteArrayOf((17 + data.size).toByte(), 0x21) + id + data
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java,
            "parseFromBytes", from(ByteArray::class.java, bytes))
        return ScanResult(device, event, primary, secondary, 1, 0, -70, 0, record, 0)
    }

    @Test fun onlyAcceptsCompleteConnectableCodedAdvertisementsForThisServiceAndDynamicPsm() {
        val parameters = CodedDiscovery.parameters()
        assertFalse(parameters.isLegacy || parameters.isScannable)
        assertTrue(parameters.isConnectable)
        assertEquals(PHY_LE_CODED, parameters.primaryPhy)
        assertEquals(PHY_LE_CODED, parameters.secondaryPhy)
        for (psm in listOf(0x80, 0xff)) {
            val data = CodedDiscovery.data(service, psm)
            assertFalse(data.includeDeviceName)
            assertEquals(listOf(service), data.serviceUuids)
            val payload = data.serviceData.getValue(service)
            assertEquals(psm, CodedDiscovery.channel(service, result(payload)))
            assertNull(CodedDiscovery.channel(ParcelUuid(UUID.randomUUID()), result(payload)))
            assertNull(CodedDiscovery.channel(service, result(payload, includeService = false)))
            assertNull(CodedDiscovery.channel(service, result(payload, primary = PHY_LE_1M)))
            assertNull(CodedDiscovery.channel(service, result(payload, secondary = PHY_LE_2M)))
            for (flags in listOf(0, 0x11, 0x41)) {
                assertNull(CodedDiscovery.channel(service, result(payload, event = flags)))
            }
        }
        for (data in listOf(byteArrayOf(), byteArrayOf(0x7f), byteArrayOf(-1, 1))) {
            assertNull(CodedDiscovery.channel(service, result(data)))
        }
        assertThrows(IllegalArgumentException::class.java) { CodedDiscovery.data(service, 0x100) }
    }

    private fun withGatt(block: (BluetoothGatt, Radio) -> Unit) {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
        var progress = 0
        val link = CodedLink(app, main, false, service.uuid, { progress++ },
            { channels.add(it) }, { fault, _ -> failures.add(fault) })
        link.use {
            link.start()
            val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")
            scans.submit {}.get(3, TimeUnit.SECONDS)
            val scan = scanner.activeScans.single()
            val settings = checkNotNull(scan.scanSettings())
            assertFalse(settings.legacy)
            assertEquals(PHY_LE_CODED, settings.phy)
            assertEquals(service, scan.scanFilters().single().serviceUuid)
            val found = result(byteArrayOf(-1))
            val receiver = checkNotNull(scan.scanCallback())
            repeat(2) { receiver.onScanResult(1, found) }
            scans.submit {}.get(3, TimeUnit.SECONDS)
            assertTrue(scanner.activeScans.isEmpty())
            assertEquals(1, progress)
            val gatt = shadowOf(device).bluetoothGatts.last()
            val radio = shadowOf(gatt) as Radio
            val callback = radio.gattCallback
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S2), radio.requested)
            block(gatt, radio)
            link.close()
            assertTrue(radio.isClosed)
            callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            callback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            receiver.onScanResult(1, found)
            loop.idleFor(Duration.ofSeconds(11))
            assertEquals(1, progress)
        }
    }

    @Test fun onlyOpensChannelAfterCodedReadbackAndRejectsLaterDowngrade() {
        withGatt { gatt, radio ->
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(1, radio.reads)
            assertTrue(channels.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            for (attempt in 1..150) {
                loop.idle()
                if (channels.isNotEmpty() || failures.isNotEmpty()) break
                Thread.sleep(10)
            }
            loop.idleFor(Duration.ofSeconds(11))
            assertEquals(1, radio.reads)
            assertTrue(radio.rssiReads > 0)
            assertEquals(BluetoothGatt.CONNECTION_PRIORITY_HIGH, radio.priority)
            assertTrue(channels.single().isConnected)
            assertTrue(failures.isEmpty())
            // Transient PHY update error re-verifies instead of dropping a healthy Coded link.
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_FAILURE)
            assertEquals(2, radio.reads)
            assertTrue(failures.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertTrue(failures.isEmpty())
            // Weak RSSI switches to S8; strong RSSI returns to S2.
            radio.gattCallback.onReadRemoteRssi(gatt, -85, BluetoothGatt.GATT_SUCCESS)
            assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8), radio.requested)
            radio.gattCallback.onReadRemoteRssi(gatt, -70, BluetoothGatt.GATT_SUCCESS)
            assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S2), radio.requested)
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            channels.single().close()
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun transientGattErrorRetriesUpToTwiceBeforeFailing() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
        val link = CodedLink(app, main, false, service.uuid, {}, { channels.add(it) },
            { fault, _ -> failures.add(fault) })
        link.use {
            link.start()
            val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")
            scans.submit {}.get(3, TimeUnit.SECONDS)
            val scan = scanner.activeScans.single()
            checkNotNull(scan.scanCallback()).onScanResult(1, result(byteArrayOf(-1)))
            scans.submit {}.get(3, TimeUnit.SECONDS)
            repeat(2) { attempt ->
                val gatt = shadowOf(device).bluetoothGatts.last()
                val radio = shadowOf(gatt) as Radio
                radio.gattCallback.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
                assertTrue(radio.isClosed)
                assertTrue(failures.isEmpty())
                loop.idleFor(Duration.ofMillis(650))
                assertEquals(attempt + 2, shadowOf(device).bluetoothGatts.size)
            }
            val finalGatt = shadowOf(device).bluetoothGatts.last()
            val finalRadio = shadowOf(finalGatt) as Radio
            finalRadio.gattCallback.onConnectionStateChange(finalGatt, 133, BluetoothProfile.STATE_DISCONNECTED)
            assertEquals(listOf(Fault.BT_CONNECT), failures)
        }
    }

    @Test fun fallbackReadRejectsOneSidedCodedPhy() {
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(3))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_1M, 0)
        }
        assertTrue(channels.isEmpty())
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun missingPhyReadFailsOnceAndCancellationSuppressesLateCallbacks() {
        withGatt { _, _ -> loop.idleFor(Duration.ofSeconds(11)) }
        assertEquals(listOf(Fault.BT_PHY), failures)
        failures.clear()
        withGatt { _, _ -> /* Close while waiting for PHY confirmation. */ }
        assertTrue(failures.isEmpty())
        assertTrue(channels.isEmpty())
    }

    @Test fun closingBeforeMainDeliveryAbortsCompletedSocket() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val socket = device.createL2capChannel(0x80)
        val opened = CompletableFuture<Thread>()
        BluetoothConnector(main, { channels.add(it) }, { fault, _ -> failures.add(fault) }).use { connector ->
            connector.connect {
                opened.complete(Thread.currentThread())
                socket
            }
            opened.get(3, TimeUnit.SECONDS).join(3000)
            assertTrue(socket.isConnected)
        }
        loop.idle()
        assertFalse(socket.isConnected)
        assertTrue(channels.isEmpty())
        assertTrue(failures.isEmpty())
    }
}
