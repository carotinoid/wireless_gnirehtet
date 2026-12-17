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
        var reads = 0
        var mtu = 0
        var rssiReads = 0
        var skipRssi = false
        var unsupported = false
        val options = mutableListOf<Int>()
        var reject = false
        val priorities = mutableListOf<Int>()
        @Implementation fun setPreferredPhy(tx: Int, rx: Int, option: Int) {
            options.add(option)
            if (unsupported) throw UnsupportedOperationException()
            if (reject) throw SecurityException()
            requested = listOf(tx, rx, option)
        }
        @Implementation override fun requestMtu(mtu: Int): Boolean {
            this.mtu = mtu
            return !reject
        }
        @Implementation override fun requestConnectionPriority(connectionPriority: Int): Boolean {
            priorities.add(connectionPriority)
            return !reject
        }
        @Implementation fun readRemoteRssi(): Boolean { rssiReads++; return !skipRssi }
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
    private lateinit var current: CodedLink

    private fun result(data: ByteArray, event: Int = 1, primary: Int = PHY_LE_CODED,
                       secondary: Int = PHY_LE_CODED, includeService: Boolean = true, rssi: Int = -70): ScanResult {
        // Bluetooth's 128-bit service UUID list and service data structures.
        val id = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(service.uuid.leastSignificantBits).putLong(service.uuid.mostSignificantBits).array()
        val services = if (includeService) byteArrayOf(17, 7) + id else byteArrayOf()
        val bytes = services + byteArrayOf((17 + data.size).toByte(), 0x21) + id + data
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java,
            "parseFromBytes", from(ByteArray::class.java, bytes))
        return ScanResult(device, event, primary, secondary, 1, 0, rssi, 0, record, 0)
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

    private fun withGatt(rssi: Int = -70, unsupported: Boolean = false, block: (BluetoothGatt, Radio) -> Unit) {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
        var progress = 0
        val link = CodedLink(app, main, false, service.uuid, { progress++ },
            { channels.add(it) }, { fault, _ -> failures.add(fault) })
        link.use {
            current = link
            link.start()
            val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")
            scans.submit {}.get(3, TimeUnit.SECONDS)
            val scan = scanner.activeScans.single()
            val settings = checkNotNull(scan.scanSettings())
            assertFalse(settings.legacy)
            assertEquals(PHY_LE_CODED, settings.phy)
            assertEquals(service, scan.scanFilters().single().serviceUuid)
            val found = result(byteArrayOf(-1), rssi = rssi)
            val receiver = checkNotNull(scan.scanCallback())
            repeat(2) { receiver.onScanResult(1, found) }
            scans.submit {}.get(3, TimeUnit.SECONDS)
            assertTrue(scanner.activeScans.isEmpty())
            assertEquals(1, progress)
            val gatt = shadowOf(device).bluetoothGatts.last()
            val radio = shadowOf(gatt) as Radio
            radio.unsupported = unsupported
            val callback = radio.gattCallback
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            val option = if (rssi in -75..-1) PHY_OPTION_S2 else PHY_OPTION_S8
            if (!unsupported) assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, option), radio.requested)
            assertEquals(0, radio.mtu)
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

    @Test fun confirmedCodedConnectionTunesBothDirectionsAndRestoresPriority() {
        val events = mutableListOf<LogEvent>()
        val hints = mutableListOf<Int>()
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(247, radio.mtu)
            cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
            assertEquals(517, current.stats.mtu)
            val start = android.os.SystemClock.elapsedRealtime()
            current.tune(start, TrafficSample())
            assertEquals(0, radio.rssiReads)
            current.activate(true, { hints.add(it) }, { events.add(it) })
            current.tune(start, TrafficSample())
            fun sample(seconds: Long, signal: Int) {
                cb.onReadRemoteRssi(gatt, signal, 0)
                loop.idleFor(Duration.ofSeconds(5))
                current.tune(start + seconds * 1000, TrafficSample(received = seconds * 2_000))
            }
            sample(5, -90)
            assertEquals(true, current.stats.high)
            sample(10, -88)
            assertEquals(8, current.stats.coding)
            assertEquals(false, current.stats.high)
            assertEquals(PHY_OPTION_S8, radio.requested?.last())
            for (seconds in 15L..30L step 5L) sample(seconds, -58)
            assertEquals(PHY_OPTION_S2, radio.requested?.last())
            assertEquals(listOf(2, 8, 2), hints)
            assertEquals(2, current.stats.changes)
            assertEquals(listOf(LogEvent.CODED_TUNING, LogEvent.CODED_TUNING), events)
            assertEquals(listOf(1, 0, 1), radio.priorities)
            current.close()
            assertEquals(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, radio.priorities.last())
            cb.onReadRemoteRssi(gatt, -99, 0)
            cb.onMtuChanged(gatt, 23, 0)
            assertEquals(-58, current.stats.rssi)
            assertEquals(517, current.stats.mtu)
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun optionalMtuAndPhyRejectionsDoNotCloseAnExistingCodedChannel() {
        withGatt(-92) { gatt, radio ->
            val cb = radio.gattCallback
            radio.reject = true
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(8, current.stats.coding)
            assertTrue(current.stats.failed)
            assertNull(current.stats.mtu)
            val hints = mutableListOf<Int>()
            current.activate(false, { hints.add(it) }, {})
            current.tune(0, TrafficSample())
            assertEquals(1, radio.rssiReads)
            assertTrue(hints.isEmpty())
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertTrue(failures.isEmpty())
            cb.onPhyRead(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            assertEquals(listOf(Fault.BT_PHY), failures)
        }
    }

    private fun waitForChannel() {
        repeat(300) {
            loop.idle()
            if (channels.isNotEmpty() || failures.isNotEmpty()) return
            Thread.sleep(10)
        }
        fail("No CoC callback")
    }

    @Test fun unansweredMtuExchangeAndSignalReadsTimeOutWithoutAffectingData() {
        withGatt(-92) { gatt, radio ->
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.activate(false, { fail(); false }, {})
            current.tune(0, TrafficSample())
            assertEquals(0, radio.rssiReads)
            repeat(2) {
                loop.idleFor(Duration.ofSeconds(5))
                current.tune(5_000L * (it + 1), TrafficSample())
            }
            assertEquals(2, radio.rssiReads)
            assertTrue(current.stats.failed)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun unsupportedPreferenceStillRequiresCodedReadbackAndCanAdviseTheProvider() {
        withGatt(unsupported = true) { gatt, radio ->
            assertEquals(listOf(PHY_OPTION_S2, PHY_OPTION_S8), radio.options)
            assertTrue(failures.isEmpty())
            assertTrue(channels.isEmpty())
            loop.idleFor(Duration.ofSeconds(2))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            val events = mutableListOf<LogEvent>()
            val hints = mutableListOf<Int>()
            current.activate(true, { hints.add(it) }, { events.add(it) })
            assertEquals(listOf(8), hints)
            assertEquals(listOf(LogEvent.CODED_FALLBACK), events)
            assertNull(current.stats.coding)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        channels.clear()
        withGatt(-95, unsupported = true) { gatt, radio ->
            assertEquals(listOf(PHY_OPTION_S8), radio.options)
            assertTrue(failures.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_1M, 0)
            assertEquals(listOf(Fault.BT_PHY), failures)
            assertTrue(channels.isEmpty())
        }
    }

    @Test fun repeatedRssiFailuresBackOffButTrafficPriorityStillResponds() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            cb.onMtuChanged(gatt, 247, 0)
            current.activate(false, { false }, {})
            fun tick(seconds: Long, bytes: Long) {
                loop.idleFor(Duration.ofSeconds(seconds))
                current.tune(android.os.SystemClock.elapsedRealtime(), TrafficSample(received = bytes))
            }
            radio.skipRssi = true
            tick(0, 0)
            tick(5, 0)
            radio.skipRssi = false
            tick(5, 5000)
            assertEquals(2, radio.rssiReads)
            assertEquals(true, current.stats.high)
            tick(5, 5000)
            assertEquals(3, radio.rssiReads)
            cb.onReadRemoteRssi(gatt, 127, BluetoothGatt.GATT_FAILURE)
            repeat(3) { tick(5, 5000) }
            assertEquals(3, radio.rssiReads)
            assertEquals(false, current.stats.high)
            tick(5, 5000)
            cb.onReadRemoteRssi(gatt, -68, 0)
            tick(5, 5000)
            assertEquals(5, radio.rssiReads)
            assertEquals(-68, current.stats.rssi)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun onlyOpensChannelAfterCodedReadbackAndRejectsLaterDowngrade() {
        withGatt { gatt, radio ->
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(1, radio.reads)
            assertTrue(channels.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            loop.idleFor(Duration.ofSeconds(11))
            assertEquals(1, radio.reads)
            assertTrue(channels.single().isConnected)
            assertTrue(failures.isEmpty())
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            channels.single().close()
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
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

    @Test fun transientPhyReadErrorRetriesOnceBeforeFailing() {
        withGatt(-92) { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            assertTrue(failures.isEmpty())
            loop.idleFor(Duration.ofMillis(1500))
            assertEquals(2, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_SUCCESS)
            waitForChannel()
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
        channels.clear()
        withGatt(-92) { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            loop.idleFor(Duration.ofMillis(1500))
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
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
