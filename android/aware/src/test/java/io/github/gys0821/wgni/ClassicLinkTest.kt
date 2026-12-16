package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.time.Duration
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClassicLinkTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val provider = adapter.getRemoteDevice("12:34:56:78:9A:BC")
    private val other = adapter.getRemoteDevice("21:43:65:87:A9:CB")
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val code = PairCode.generate()
    private val service = BluetoothProtocol.serviceId(Transport.CLASSIC, code, false)
    private val failures = mutableListOf<Fault>()
    private var progress = 0
    private var delivered = 0
    private val link = ClassicLink(app, main, false, service, { progress++ }, {
        delivered++
        it.close()
    }, { fault, _ -> failures.add(fault) })

    @Before fun setup() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(provider).setFetchUuidsWithSdpResult(true)
        shadowOf(other).setFetchUuidsWithSdpResult(true)
    }

    @After fun reset() {
        link.close()
        loop.idle()
    }

    private fun send(intent: Intent) {
        app.sendBroadcast(intent)
        loop.idle()
    }

    private fun found(device: BluetoothDevice, rssi: Int = -80) = send(Intent(BluetoothDevice.ACTION_FOUND)
        .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        .putExtra(BluetoothDevice.EXTRA_RSSI, rssi.toShort()))

    private fun finishInquiry() {
        adapter.cancelDiscovery()
        send(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
    }

    private fun uuids(device: BluetoothDevice, uuid: UUID) = send(Intent(BluetoothDevice.ACTION_UUID)
        .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(uuid))))

    private fun awaitSocket() {
        for (attempt in 1..200) {
            loop.idle()
            if (delivered > 0 || failures.isNotEmpty()) break
            Thread.sleep(10)
        }
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(1, delivered)
        assertEquals(1, progress)
        assertEquals(provider, link.provider)
        assertEquals(BluetoothDevice.BOND_NONE, provider.bondState)
        assertFalse(adapter.isDiscovering)
    }

    @Test fun onlyFreshMatchingSdpForDiscoveredDeviceOpensUnbondedSocket() {
        shadowOf(other).setUuids(arrayOf(ParcelUuid(service)))
        shadowOf(adapter).setBondedDevices(setOf(other))
        link.start(null)
        assertTrue(adapter.isDiscovering)
        uuids(provider, service)
        found(other)
        found(other)
        found(provider)
        finishInquiry()
        assertEquals(1, shadowOf(other).fetchUuidsWithSdpCount)
        uuids(provider, service) // Not the device currently being probed.
        assertNull(link.provider)
        uuids(other, BluetoothProtocol.serviceId(Transport.CLASSIC, code, true))
        assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
        loop.idleFor(Duration.ofMillis(1500))
        assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
        uuids(other, service) // Already answered with an explicit mismatch.
        assertEquals(0, progress)
        uuids(provider, service)
        uuids(provider, service)
        awaitSocket()
        assertEquals(ClassicStats(found = 2, queried = 2, missed = 1, matched = true), link.stats)
    }

    @Test fun serviceHintThenStrongestSignalTakePriorityButNeverBypassSdp() {
        val hinted = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(hinted).setUuids(arrayOf(ParcelUuid(service)))
        shadowOf(hinted).setFetchUuidsWithSdpResult(true)
        link.start(null)
        found(other, -50)
        found(provider, -77)
        found(provider, -30)
        found(hinted, -98)
        finishInquiry()
        assertEquals(1, shadowOf(hinted).fetchUuidsWithSdpCount)
        assertNull(link.provider)
        send(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, hinted))
        loop.idleFor(Duration.ofMillis(1499))
        assertEquals(1, link.stats.queried)
        loop.idleFor(Duration.ofMillis(1))
        assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
        assertEquals(0, shadowOf(other).fetchUuidsWithSdpCount)
        uuids(provider, service)
        awaitSocket()
        assertEquals(ClassicStats(found = 3, queried = 2, missed = 1, matched = true), link.stats)
    }

    @Test fun fourSilentCandidatesDoNotBlockFifthOrCauseAnSdpBurst() {
        link.start(null)
        for (suffix in 10..13) {
            val device = adapter.getRemoteDevice("02:00:00:00:00:$suffix")
            shadowOf(device).setFetchUuidsWithSdpResult(true)
            found(device)
        }
        found(provider)
        finishInquiry()
        assertEquals(1, link.stats.queried)
        loop.idleFor(Duration.ofMillis(4500))
        assertEquals(4, link.stats.queried)
        loop.idleFor(Duration.ofMillis(2499))
        assertEquals(4, link.stats.queried)
        assertEquals(0, link.stats.timedOut)
        loop.idleFor(Duration.ofMillis(1))
        assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
        uuids(provider, service)
        awaitSocket()
        loop.idleFor(Duration.ofSeconds(20))
        assertEquals(ClassicStats(found = 5, queried = 5, timedOut = 1, matched = true), link.stats)
    }

    @Test fun negativeDispatchIsNotAnOutstandingRequest() {
        shadowOf(other).setFetchUuidsWithSdpResult(false)
        link.start(null)
        found(other)
        found(provider)
        finishInquiry()
        uuids(other, service)
        assertEquals(0, progress)
        assertEquals(ClassicStats(found = 2, queried = 1, missed = 1), link.stats)
        loop.idleFor(Duration.ofMillis(1500))
        uuids(provider, service)
        awaitSocket()
    }

    @Test fun timedOutMatchCancelsOurRepeatedInquiryButUnknownDeviceCannotClaimIt() {
        link.start(null)
        found(provider)
        finishInquiry()
        loop.idleFor(Duration.ofSeconds(8))
        assertTrue(adapter.isDiscovering)
        assertEquals(1, link.stats.timedOut)
        uuids(other, service)
        assertNull(link.provider)
        uuids(provider, service)
        awaitSocket()
        assertTrue(link.stats.late)
        assertTrue(link.stats.matched)
    }

    @Test fun anotherAppsInquiryDelaysSdpAndConnectionWithoutBeingCancelled() {
        adapter.startDiscovery()
        link.start(null)
        found(provider)
        loop.idleFor(Duration.ofSeconds(17))
        assertTrue(adapter.isDiscovering)
        assertEquals(0, link.stats.queried)
        adapter.cancelDiscovery()
        loop.idleFor(Duration.ofMillis(500))
        assertEquals(1, link.stats.queried)
        adapter.startDiscovery()
        uuids(provider, service)
        assertTrue(adapter.isDiscovering)
        assertEquals(0, progress)
        adapter.cancelDiscovery()
        loop.idleFor(Duration.ofMillis(500))
        awaitSocket()
    }

    @Test fun previousServiceIsOnlyAnOptInHintAfterASuccessfulQuery() {
        val previous = UUID.randomUUID()
        link.previousService = previous
        link.start(null)
        found(provider)
        uuids(provider, previous)
        finishInquiry()
        uuids(other, previous)
        loop.idleFor(Duration.ofSeconds(3))
        assertNull(link.provider)
        uuids(provider, previous)
        loop.idleFor(Duration.ofMillis(1999))
        assertNull(link.provider)
        loop.idleFor(Duration.ofMillis(1))
        awaitSocket()
        assertTrue(link.usedPrevious)
        assertEquals(ClassicStats(found = 1, queried = 1, missed = 1, reused = true), link.stats)
    }

    @Test fun currentUuidPreemptsPreviousServiceHintAndCancelsFallback() {
        val previous = UUID.randomUUID()
        link.previousService = previous
        link.start(null)
        found(other)
        found(provider)
        finishInquiry()
        uuids(other, previous)
        loop.idleFor(Duration.ofMillis(1500))
        uuids(provider, service)
        loop.idleFor(Duration.ofSeconds(3))
        awaitSocket()
        assertFalse(link.usedPrevious)
        assertTrue(link.stats.matched)
        assertFalse(link.stats.reused)
    }

    @Test fun expiredPreviousServiceHintIsNeverUsedForConnection() {
        val previous = UUID.randomUUID()
        link.previousService = previous
        link.start(null)
        found(provider)
        finishInquiry()
        loop.idleFor(Duration.ofSeconds(8))
        uuids(provider, previous)
        loop.idleFor(Duration.ofSeconds(3))
        assertNull(link.provider)
        assertEquals(0, progress)
        assertFalse(link.usedPrevious)
    }

    @Test fun repeatInquiryAfterWrongCodeAndRecoverFromLostScanAndSdpCallbacks() {
        link.start(null)
        found(other)
        finishInquiry()
        uuids(other, BluetoothProtocol.serviceId(Transport.CLASSIC, PairCode.generate(), false))
        assertNull(link.provider)
        loop.idleFor(Duration.ofSeconds(1))
        assertTrue(adapter.isDiscovering)
        found(other)
        found(provider)
        loop.idleFor(Duration.ofSeconds(16))
        assertFalse(adapter.isDiscovering)
        assertEquals(2, shadowOf(other).fetchUuidsWithSdpCount)
        loop.idleFor(Duration.ofSeconds(7))
        assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
        uuids(provider, service)
        awaitSocket()
    }

    @Test fun closingDuringSdpDiscardsCallbacksAndNeverRestartsSearch() {
        link.start(null)
        found(provider)
        finishInquiry()
        link.close()
        uuids(provider, service)
        loop.idleFor(Duration.ofMinutes(3))
        assertEquals(0, progress)
        assertFalse(adapter.isDiscovering)
        assertTrue(failures.isEmpty())
    }

    @Test fun stopCancelsOurInquiryAndLeavesOtherInquiriesAlone() {
        link.start(null)
        assertTrue(adapter.isDiscovering)
        link.close()
        assertFalse(adapter.isDiscovering)
        adapter.startDiscovery()
        ClassicLink(app, main, false, service, {}, { it.close() }, { _, _ -> fail() }).use {
            it.start(null)
        }
        assertTrue(adapter.isDiscovering)
        adapter.cancelDiscovery()
    }

    @Test fun knownProviderInSameSessionDoesNotNeedToBecomeDiscoverableAgain() {
        link.start(provider)
        awaitSocket()
        assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
        assertEquals(ClassicStats(reused = true), link.stats)
        assertFalse(link.usedPrevious)
    }
}
