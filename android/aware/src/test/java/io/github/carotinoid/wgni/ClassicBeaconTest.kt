package io.github.carotinoid.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.*
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ClassicBeaconTest.Radio::class])
class ClassicBeaconTest {
    @Implements(BluetoothLeAdvertiser::class)
    class Radio {
        var starts = 0
        var stops = 0
        lateinit var settings: AdvertiseSettings
        lateinit var data: AdvertiseData
        lateinit var callback: AdvertiseCallback

        @Implementation fun startAdvertising(settings: AdvertiseSettings, data: AdvertiseData,
                                              callback: AdvertiseCallback) {
            starts++
            this.settings = settings
            this.data = data
            this.callback = callback
        }

        @Implementation fun stopAdvertising(callback: AdvertiseCallback) {
            assertSame(this.callback, callback)
            stops++
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val scanner get() = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
    private val radio get() = Shadow.extract<Radio>(requireNotNull(adapter.bluetoothLeAdvertiser))
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val service = UUID.randomUUID()
    private val found = mutableListOf<BluetoothDevice?>()
    private val events = mutableListOf<String>()
    private val beacons = mutableListOf<ClassicBeacon>()

    @Before fun enable() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    private fun beacon(host: Boolean, id: UUID = service, budget: ScanWindow? = null) =
        ClassicBeacon(app, main, host, id, { found.add(it) }, { events.add(it) }, budget).also { beacons.add(it) }

    private fun executor(beacon: ClassicBeacon) = getField<ExecutorService>(beacon, "scans")

    private fun scan(beacon: ClassicBeacon): ScanCallback {
        executor(beacon).submit {}.get(3, SECONDS)
        loop.idle()
        return requireNotNull(scanner.activeScans.single().scanCallback())
    }

    private fun wanted() = requireNotNull(scanner.activeScans.single().scanFilters().single().serviceUuid)
    private fun settings() = requireNotNull(scanner.activeScans.single().scanSettings())

    @After fun cleanup() {
        beacons.forEach {
            it.close()
            assertTrue(executor(it).awaitTermination(3, SECONDS))
        }
        loop.idle()
    }

    @Test fun complementaryRoleFiltersUseSmallLegacyAdvertisementsOnlyWhenReady() {
        val a = beacon(true)
        a.start()
        scan(a)
        val provider = radio.data.serviceUuids.single()
        val reverse = wanted()
        assertNotEquals(provider, reverse)
        assertNotEquals(ParcelUuid(service), provider)
        assertFalse(radio.data.includeDeviceName || radio.data.includeTxPowerLevel || radio.settings.isConnectable)
        assertTrue(radio.data.serviceData.isEmpty())
        assertTrue(settings().legacy)
        assertEquals(PHY_LE_1M, settings().phy)
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, settings().scanMode)
        a.close()
        assertTrue(executor(a).awaitTermination(3, SECONDS))
        val b = beacon(false)
        b.start()
        val original = scan(b)
        assertEquals(1, radio.starts)
        assertEquals(provider, wanted())
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, settings().scanMode)
        b.reverseReady()
        assertEquals(reverse, radio.data.serviceUuids.single())
        val old = radio.callback
        b.stopReverse()
        b.reverseReady()
        old.onStartSuccess(radio.settings)
        radio.callback.onStartSuccess(radio.settings)
        assertEquals(listOf("scanning", "scanning", "advertising"), events)
        b.stopReverse()
        assertSame(original, scan(b))
        assertEquals(3, radio.stops)
        b.close()
        assertTrue(executor(b).awaitTermination(3, SECONDS))
        val other = beacon(true, UUID.randomUUID())
        other.start()
        scan(other)
        assertNotEquals(provider, radio.data.serviceUuids.single())
        assertNotEquals(reverse, wanted())
    }

    private fun seen(device: BluetoothDevice, id: ParcelUuid, legacy: Boolean = true): ScanResult {
        val bytes = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).put(17).put(7)
            .putLong(id.uuid.leastSignificantBits).putLong(id.uuid.mostSignificantBits).array()
        val record = callStaticMethod<ScanRecord>(ScanRecord::class.java, "parseFromBytes",
            from(ByteArray::class.java, bytes))
        return ScanResult(device, if (legacy) 16 else 0, PHY_LE_1M, 0, 1, 0, -62, 0, record, 0)
    }

    @Test fun presenceDoesNotConvertPrivateAddressesAndOnlySafeHintsAreForwarded() {
        val b = beacon(false)
        b.start()
        val receiver = scan(b)
        val id = wanted()
        val device = adapter.getRemoteDevice("02:00:00:00:00:01")
        shadowOf(device).setType(DEVICE_TYPE_DUAL)
        setField(device, "mAddressType", ADDRESS_TYPE_RANDOM)
        receiver.onScanResult(1, seen(device, ParcelUuid(service)))
        receiver.onScanResult(1, seen(device, id, legacy = false))
        assertTrue(found.isEmpty())
        repeat(3) { receiver.onScanResult(1, seen(device, id)) }
        assertEquals(listOf<BluetoothDevice?>(null), found)
        loop.idleFor(Duration.ofSeconds(1))
        setField(device, "mAddressType", ADDRESS_TYPE_PUBLIC)
        receiver.onScanResult(1, seen(device, id))
        assertSame(device, found.last())
        loop.idleFor(Duration.ofSeconds(5))
        shadowOf(device).setType(DEVICE_TYPE_LE)
        shadowOf(device).setBondState(BOND_BONDED)
        receiver.onScanResult(1, seen(device, id))
        assertNull(found.last())
        loop.idleFor(Duration.ofSeconds(5))
        shadowOf(device).setType(DEVICE_TYPE_CLASSIC)
        receiver.onScanResult(1, seen(device, id))
        assertEquals(listOf(null, device, null, device), found)
        b.close()
        loop.idleFor(Duration.ofSeconds(5))
        receiver.onScanResult(1, seen(device, id))
        assertEquals(4, found.size)
    }

    @Test fun receiverRechecksScanBudgetWithoutDelayingOrRestartingReverseAdvertising() {
        val budget = ScanWindow()
        budget.started(SystemClock.elapsedRealtime())
        val b = beacon(false, budget = budget)
        b.start()
        b.reverseReady()
        radio.callback.onStartSuccess(radio.settings)
        loop.idleFor(Duration.ofSeconds(4))
        budget.started(SystemClock.elapsedRealtime()) // Coded search during the initial cooldown
        b.start()
        loop.idleFor(Duration.ofMillis(6_499))
        executor(b).submit {}.get(3, SECONDS)
        assertTrue(scanner.activeScans.isEmpty())
        assertEquals(listOf("advertising"), events)
        loop.idleFor(Duration.ofMillis(1))
        val callback = scan(b)
        assertTrue(budget.delay(SystemClock.elapsedRealtime(), helper = true) > 0)
        loop.idleFor(Duration.ofSeconds(31))
        assertSame(callback, scan(b))
        assertEquals(listOf("advertising", "scanning"), events)
        assertEquals(1, radio.starts)
        assertEquals(0, radio.stops)
    }

    @Test fun reverseWorksWithoutScanAndReportsOneFailurePerUnavailableWindow() {
        val b = beacon(false)
        b.start(scan = false)
        b.reverseReady()
        val stale = radio.callback
        loop.idleFor(Duration.ofSeconds(6))
        stale.onStartSuccess(radio.settings)
        b.reverseReady()
        radio.callback.onStartFailure(3)
        shadowOf(app).denyPermissions(BLUETOOTH_ADVERTISE)
        b.reverseReady()
        assertEquals(List(3) { "advertiseFailed" }, events)
        assertTrue(scanner.activeScans.isEmpty())
        assertEquals(2, radio.starts)
        assertEquals(2, radio.stops)
    }

    @Test fun fastChangesAreBoundedAndOldControllerEventsCannotStopNewScan() {
        val a = beacon(true)
        a.start()
        val old = scan(a)
        repeat(8) { a.setFast(true) }
        loop.idle()
        val current = scan(a)
        assertNotSame(old, current)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, settings().scanMode)
        assertEquals(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY, radio.settings.mode)
        radio.callback.onStartSuccess(radio.settings)
        old.onScanFailed(1)
        a.setFast(false)
        a.setFast(true)
        loop.idleFor(Duration.ofSeconds(20))
        assertSame(current, scan(a))
        assertEquals(2, radio.starts)
        current.onScanFailed(3)
        current.onScanFailed(3)
        a.close()
        assertTrue(executor(a).awaitTermination(3, SECONDS))
        assertTrue(scanner.activeScans.isEmpty())
        assertEquals(listOf("scanning", "scanning", "advertising", "scanFailed"), events)
    }
}
