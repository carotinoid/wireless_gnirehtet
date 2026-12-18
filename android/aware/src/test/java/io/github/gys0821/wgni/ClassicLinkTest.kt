package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_ADVERTISE
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.IOException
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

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
    private val selections = mutableListOf<BluetoothDevice>()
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

    private fun inquiry(initial: ClassicStats = ClassicStats(), previous: UUID? = null) =
        ClassicInquiry(app, main, service, previous, initial, { selections.add(it) },
            { fault, _ -> failures.add(fault) })

    private fun finishInquiry() {
        adapter.cancelDiscovery()
        send(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
    }

    private fun uuids(device: BluetoothDevice, uuid: UUID) = send(Intent(BluetoothDevice.ACTION_UUID)
        .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(uuid))))

    private fun await(done: () -> Boolean) {
        for (attempt in 1..200) {
            loop.idle()
            if (done()) return
            Thread.sleep(10)
        }
        fail("Missing Classic callback. Stats ${link.stats}, failures $failures")
    }

    private fun awaitSocket() {
        await { delivered > 0 || failures.isNotEmpty() }
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(1, delivered)
        assertEquals(1, progress)
        assertEquals(provider, link.provider)
        assertEquals(BluetoothDevice.BOND_NONE, provider.bondState)
        assertFalse(adapter.isDiscovering)
    }

    @Test fun onlyFreshMatchingSdpForDiscoveredDeviceOpensUnbondedSocket() {
        shadowOf(other).setUuids(arrayOf(ParcelUuid(service)))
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
        uuids(other, UUID.randomUUID()) // A repeated mismatch cannot claim it.
        assertEquals(0, progress)
        uuids(provider, service)
        uuids(provider, service)
        awaitSocket()
        assertEquals(ClassicStats(found = 2, queried = 2, missed = 1, matched = true,
            requests = 1, finished = 1, raw = 3, dials = 1), link.stats)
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
        assertEquals(ClassicStats(found = 3, queried = 2, missed = 1, matched = true,
            requests = 1, finished = 1, raw = 4, dials = 1), link.stats)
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
        assertEquals(ClassicStats(found = 5, queried = 5, timedOut = 1, matched = true,
            requests = 1, finished = 1, raw = 5, dials = 1), link.stats)
    }

    @Test fun negativeDispatchIsNotAnOutstandingRequest() {
        shadowOf(other).setFetchUuidsWithSdpResult(false)
        link.start(null)
        found(other)
        found(provider)
        finishInquiry()
        uuids(other, UUID.randomUUID())
        assertEquals(0, progress)
        assertEquals(ClassicStats(found = 2, queried = 1, missed = 1,
            requests = 1, finished = 1, raw = 2), link.stats)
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

    @Test fun anotherAppsInquiryIsFollowedByOurOwnWithoutBeingCancelled() {
        adapter.startDiscovery()
        link.start(null)
        // Android directs ACTION_FOUND only to packages that started discovery.
        loop.idleFor(Duration.ofSeconds(17))
        assertTrue(adapter.isDiscovering)
        assertEquals(0, link.stats.requests)
        assertEquals(1, link.stats.busy)
        finishInquiry()
        assertTrue(adapter.isDiscovering)
        assertEquals(1, link.stats.requests)
        send(Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED))
        send(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)) // stale; still discovering
        send(Intent(BluetoothDevice.ACTION_FOUND).setPackage(app.packageName)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, provider))
        assertEquals(0, link.stats.queried)
        finishInquiry()
        assertEquals(1, link.stats.started)
        assertEquals(1, link.stats.finished)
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
        assertEquals(ClassicStats(found = 1, queried = 1, missed = 1, reused = true,
            requests = 1, finished = 1, raw = 1, dials = 1), link.stats)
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

    @Test fun forwardSuccessDuringCooldownCancelsTheDeferredHintScan() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        val budget = ScanWindow()
        budget.started(SystemClock.elapsedRealtime())
        link.assist(code, false, budget)
        link.start(null)
        assertTrue(adapter.isDiscovering)
        found(provider)
        finishInquiry()
        uuids(provider, service)
        awaitSocket()
        loop.idleFor(Duration.ofSeconds(7))
        assertFalse(link.stats.bleScanning)
        assertTrue(shadowOf(requireNotNull(adapter.bluetoothLeScanner)).activeScans.isEmpty())
        assertEquals(0L, budget.delay(SystemClock.elapsedRealtime(), helper = true))
    }

    @Test fun savedProviderFailureFallsBackToDiscoveryWithAFreshConnector() {
        link.start(other, fallbackToScan = true)
        assertFalse(adapter.isDiscovering)
        assertEquals(other, link.provider)
        val connector = ReflectionHelpers.getField<BluetoothConnector>(link, "connector")
        // Complete the failed direct dial before its simulated socket callback.
        connector.close()
        ReflectionHelpers.getField<(Fault, Exception?) -> Unit>(connector, "fail")(Fault.BT_CONNECT, null)
        assertTrue(adapter.isDiscovering)
        assertTrue(failures.isEmpty())
        assertNull(link.provider)
        assertNotSame(connector, ReflectionHelpers.getField<BluetoothConnector>(link, "connector"))
        found(provider)
        finishInquiry()
        uuids(other, service)
        assertNull(link.provider)
        uuids(provider, service)
        awaitSocket()
        assertTrue(link.stats.remembered)
        assertTrue(link.stats.matched)
        assertEquals(2, link.stats.dials)
    }

    @Test fun savedProviderPermissionFailureCannotStartAnInquiry() {
        link.start(provider, fallbackToScan = true)
        val connector = ReflectionHelpers.getField<BluetoothConnector>(link, "connector")
        connector.close()
        ReflectionHelpers.getField<(Fault, Exception?) -> Unit>(connector, "fail")(Fault.BT_PERMISSION, SecurityException())
        loop.idleFor(Duration.ofSeconds(10))
        assertEquals(listOf(Fault.BT_PERMISSION), failures)
        assertFalse(adapter.isDiscovering)
        assertNull(link.provider)
        assertEquals(0, delivered)
    }

    @Test fun knownProviderInSameSessionDoesNotNeedToBecomeDiscoverableAgain() {
        link.start(provider)
        awaitSocket()
        assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
        assertEquals(ClassicStats(reused = true, dials = 1), link.stats)
        assertFalse(link.usedPrevious)
    }

    @Test fun staleOrEmptyAndroidCacheDoesNotConsumeTheRealReply() {
        for (empty in listOf(true, false)) {
            selections.clear()
            inquiry().use { engine ->
                engine.start()
                found(provider)
                finishInquiry()
                if (empty) send(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, provider))
                else uuids(provider, UUID.randomUUID())
                uuids(provider, UUID.randomUUID())
                uuids(other, service)
                loop.idleFor(Duration.ofSeconds(1))
                assertTrue(adapter.isDiscovering)
                assertTrue(selections.isEmpty())
                uuids(provider, service)
                assertEquals(listOf(provider), selections)
                assertFalse(adapter.isDiscovering)
                assertEquals(ClassicStats(found = 1, queried = 1, missed = 1, matched = true, late = true,
                    requests = 2, finished = 1, raw = 1), engine.stats)
            }
        }
    }

    @Test fun reversePauseKeepsQueuedCandidatesAndTimedOutQueries() {
        inquiry().use { engine ->
            engine.start()
            found(provider, -55)
            found(other, -75)
            finishInquiry()
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            engine.pauseForReverse()
            loop.idleFor(Duration.ofSeconds(8))
            assertEquals(1, engine.stats.timedOut)
            assertEquals(0, shadowOf(other).fetchUuidsWithSdpCount)
            assertFalse(adapter.isDiscovering)
            engine.resumeAfterReverse()
            assertEquals(1, shadowOf(other).fetchUuidsWithSdpCount)
            uuids(provider, service)
            assertEquals(listOf(provider), selections)
            assertTrue(engine.stats.late)
        }
    }

    @Test fun failedForwardDuringReverseKeepsOtherMatchesAndUnqueriedCandidates() {
        val third = adapter.getRemoteDevice("33:44:55:66:77:88")
        shadowOf(third).setFetchUuidsWithSdpResult(true)
        inquiry().use { engine ->
            engine.start()
            found(provider, -55)
            found(other, -75)
            found(third, -85)
            finishInquiry()
            loop.idleFor(Duration.ofMillis(1_500))
            engine.pauseForReverse()
            uuids(provider, service)
            uuids(provider, service)
            uuids(other, service)
            assertEquals(listOf(provider), selections)
            engine.forwardDialFailed()
            loop.idle()
            assertEquals(listOf(provider, other), selections)
            engine.forwardDialFailed()
            loop.idleFor(Duration.ofSeconds(12))
            assertEquals(0, shadowOf(third).fetchUuidsWithSdpCount)
            assertTrue(engine.pausedForReverse)
            engine.resumeAfterReverse()
            assertEquals(1, shadowOf(third).fetchUuidsWithSdpCount)
            uuids(third, service)
            assertEquals(listOf(provider, other, third), selections)
        }
    }

    @Test fun previousServiceFallbackWaitsUntilForwardSearchResumes() {
        val old = UUID.randomUUID()
        inquiry(previous = old).use { engine ->
            engine.start()
            found(provider)
            finishInquiry()
            uuids(provider, old)
            engine.pauseForReverse()
            loop.idleFor(Duration.ofSeconds(24))
            assertTrue(selections.isEmpty())
            engine.resumeAfterReverse()
            loop.idleFor(Duration.ofMillis(1_999))
            assertTrue(selections.isEmpty())
            loop.idleFor(Duration.ofMillis(1))
            assertEquals(listOf(provider), selections)
            assertTrue(engine.stats.reused)
        }
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, ClassicQueueTest.PendingSocket::class])
    fun refusedForwardPreservesOriginalReverseDeadlineAndResumesInquiry() {
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        val radio = Shadow.extract<ClassicBeaconTest.Radio>(requireNotNull(adapter.bluetoothLeAdvertiser))
        link.assist(code, false)
        link.start(null)
        found(provider)
        loop.idleFor(Duration.ofSeconds(19))
        await { radio.starts == 1 }
        radio.callback.onStartSuccess(radio.settings)
        loop.idleFor(Duration.ofSeconds(1))
        ClassicQueueTest.PendingSocket.beforeReturn = { throw IOException("Connection refused") }
        try {
            uuids(provider, service)
            await { link.stats.dials == 1 && link.provider == null }
        } finally {
            ClassicQueueTest.PendingSocket.beforeReturn = null
        }
        loop.idleFor(Duration.ofMillis(22_999))
        assertFalse(adapter.isDiscovering)
        assertEquals(0, radio.stops)
        loop.idleFor(Duration.ofMillis(1))
        assertTrue(adapter.isDiscovering)
        assertEquals(1, radio.stops)
        assertEquals(1, radio.starts)
        assertTrue(failures.isEmpty())
        assertEquals(0, delivered)
    }

    @Test fun refusedDispatchCanStillReceiveAnExactSystemResultButNeverTriggersBlindFallback() {
        shadowOf(provider).setFetchUuidsWithSdpResult(false)
        inquiry().use { engine ->
            engine.start()
            found(provider)
            finishInquiry()
            loop.idleFor(Duration.ofSeconds(3))
            assertTrue(selections.isEmpty())
            uuids(other, service)
            assertTrue(selections.isEmpty())
            uuids(provider, service)
            assertEquals(listOf(provider), selections)
            assertTrue(engine.stats.late)
            assertEquals(1, engine.stats.missed)
            assertEquals(0, engine.stats.timedOut)
        }
    }

    @Test fun delayedStartedGrantsAtMostFourExtraSecondsEvenWhenRepeated() {
        inquiry().use { engine ->
            engine.start()
            engine.start()
            loop.idleFor(Duration.ofSeconds(6))
            send(Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED))
            loop.idleFor(Duration.ofSeconds(9))
            send(Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED))
            loop.idleFor(Duration.ofMillis(4_999))
            assertTrue(adapter.isDiscovering)
            loop.idleFor(Duration.ofMillis(1))
            assertFalse(adapter.isDiscovering)
            assertEquals(ClassicStats(requests = 1, started = 1), engine.stats)
        }
        loop.idleFor(Duration.ofMinutes(1))
        assertFalse(adapter.isDiscovering)
    }

    @Test fun onlyBondsWithMatchingServiceHintsAreProbedBeforeInquiry() {
        shadowOf(adapter).setBondedDevices(setOf(provider, other))
        shadowOf(provider).setUuids(arrayOf(ParcelUuid(service)))
        shadowOf(other).setUuids(arrayOf(ParcelUuid(UUID.randomUUID())))
        inquiry().use { engine ->
            engine.start()
            assertFalse(adapter.isDiscovering)
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            assertEquals(0, shadowOf(other).fetchUuidsWithSdpCount)
            uuids(provider, UUID.randomUUID())
            loop.idleFor(Duration.ofMillis(1_999))
            assertTrue(selections.isEmpty())
            loop.idleFor(Duration.ofMillis(1))
            assertEquals(listOf(provider), selections)
            assertEquals(ClassicStats(bonded = 1, found = 1, queried = 1, missed = 1, reused = true),
                engine.stats)
        }
    }

    @Test fun previousBondCacheWithoutFreshConfirmationDoesNotInitiateAConnection() {
        val old = UUID.randomUUID()
        shadowOf(adapter).setBondedDevices(setOf(provider))
        shadowOf(provider).setUuids(arrayOf(ParcelUuid(old)))
        inquiry(previous = old).use { engine ->
            engine.start()
            assertEquals(1, engine.stats.bonded)
            uuids(provider, UUID.randomUUID())
            loop.idleFor(Duration.ofSeconds(3))
            assertTrue(adapter.isDiscovering)
            assertTrue(selections.isEmpty())
            assertFalse(engine.stats.reused)
        }
    }

    @Test fun preloadedDualHintAvoidsInquiryAndCanUseExactLookupWhenSdpTimesOut() {
        shadowOf(adapter).setBondedDevices(setOf(provider))
        shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
        inquiry(initial = ClassicStats(requests = 2, busy = 1)).use { engine ->
            engine.hint(provider)
            assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
            engine.start()
            engine.hint(provider)
            assertFalse(adapter.isDiscovering)
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            loop.idleFor(Duration.ofSeconds(9))
            assertEquals(listOf(provider), selections)
            assertEquals(ClassicStats(bonded = 1, found = 1, queried = 1, timedOut = 1, reused = true,
                requests = 2, busy = 1), engine.stats)
        }
    }

    @Test fun dualHintInterruptsOwnScanButExcludedOrLeOnlyHintsDoNot() {
        shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_LE)
        shadowOf(other).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
        shadowOf(other).setUuids(arrayOf(ParcelUuid(service)))
        shadowOf(adapter).setBondedDevices(setOf(other))
        inquiry().use { engine ->
            engine.exclude(other)
            engine.start()
            engine.hint(other)
            engine.hint(provider)
            found(other)
            found(provider)
            loop.idle()
            assertTrue(adapter.isDiscovering)
            shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            engine.hint(provider)
            loop.idle()
            assertFalse(adapter.isDiscovering)
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            assertEquals(0, shadowOf(other).fetchUuidsWithSdpCount)
            uuids(other, service)
            assertTrue(selections.isEmpty())
            uuids(provider, service)
            assertEquals(listOf(provider), selections)
            assertEquals(ClassicStats(requests = 1, found = 1, raw = 2, leOnly = 1, filtered = 1,
                queried = 1, matched = true), engine.stats)
        }
    }

    @Test fun initiallyLeOnlyReportNeedsClassicCorroborationBeforeSdp() {
        shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_LE)
        shadowOf(other).setType(BluetoothDevice.DEVICE_TYPE_LE)
        inquiry().use { engine ->
            engine.start()
            found(other)
            found(provider)
            shadowOf(other).setType(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
            found(other)
            shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
            finishInquiry()
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            assertEquals(0, shadowOf(other).fetchUuidsWithSdpCount)
            assertEquals(ClassicStats(requests = 1, finished = 1, found = 1, raw = 3, leOnly = 2,
                queried = 1, filtered = 1), engine.stats)
            engine.exclude(provider)
            uuids(provider, service)
            loop.idleFor(Duration.ofSeconds(8))
            assertTrue(selections.isEmpty())
            assertEquals(0, engine.stats.timedOut)
        }
    }

    @Test fun privateLeAddressIsNeverAClassicDestinationEvenWithCachedService() {
        shadowOf(provider).setType(BluetoothDevice.DEVICE_TYPE_DUAL)
        ReflectionHelpers.setField(provider, "mAddressType", BluetoothDevice.ADDRESS_TYPE_RANDOM)
        shadowOf(provider).setUuids(arrayOf(ParcelUuid(service)))
        shadowOf(adapter).setBondedDevices(setOf(provider))
        inquiry().use { engine ->
            engine.hint(provider)
            engine.start()
            found(provider)
            finishInquiry()
            uuids(provider, service)
            loop.idleFor(Duration.ofSeconds(3))
            assertEquals(0, engine.stats.bonded)
            assertEquals(1, engine.stats.leOnly)
            assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
            assertTrue(selections.isEmpty())
        }
    }

    @Test @Config(sdk = [30]) fun phoneIsFirstButMisclassifiedClassicPeerCanStillMatchOnAndroid11() {
        fun report(device: BluetoothDevice, type: Int) {
            val cod = ReflectionHelpers.callConstructor(BluetoothClass::class.java, from(Int::class.java, type))
            send(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(BluetoothDevice.EXTRA_CLASS, cod))
        }
        inquiry().use { engine ->
            engine.start()
            report(provider, BluetoothClass.Device.Major.PERIPHERAL)
            report(other, BluetoothClass.Device.Major.PHONE)
            finishInquiry()
            assertEquals(1, shadowOf(other).fetchUuidsWithSdpCount)
            assertEquals(0, shadowOf(provider).fetchUuidsWithSdpCount)
            loop.idleFor(Duration.ofMillis(1500))
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            uuids(provider, service)
            assertEquals(listOf(provider), selections)
        }
    }

    @Test fun fullQueueKeepsStrongestCandidateAndMalformedReportsAreCounted() {
        inquiry().use { engine ->
            engine.start()
            send(Intent(BluetoothDevice.ACTION_FOUND))
            repeat(32) { index ->
                found(adapter.getRemoteDevice("02:00:00:00:01:" + (index + 10).toString()))
            }
            found(other, -95)
            found(provider, -20)
            finishInquiry()
            assertEquals(35, engine.stats.raw)
            assertEquals(3, engine.stats.filtered)
            assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
            uuids(provider, service)
            assertEquals(listOf(provider), selections)
        }
    }
}
