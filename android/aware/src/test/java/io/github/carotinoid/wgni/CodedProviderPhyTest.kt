package io.github.carotinoid.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowBluetoothManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [CodedProviderPhyTest.Radio::class, CodedProviderPhyTest.Commands::class])
class CodedProviderPhyTest {
    @Implements(BluetoothManager::class)
    class Radio : ShadowBluetoothManager() {
        val started = CountDownLatch(1)
        val callbacks = mutableListOf<BluetoothGattServerCallback>()
        var pause: CountDownLatch? = null
        var server: BluetoothGattServer? = null
        var replay: BluetoothDevice? = null
        var registrationThread: Thread? = null
        var denied = false

        @Implementation fun openGattServer(context: Context, callback: BluetoothGattServerCallback): BluetoothGattServer? {
            registrationThread = Thread.currentThread()
            callbacks.add(callback)
            started.countDown()
            pause?.await(3, TimeUnit.SECONDS)
            if (denied) throw SecurityException()
            if (server != null) replay?.let {
                callback.onConnectionStateChange(it, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            }
            return server
        }
    }

    @Implements(BluetoothGattServer::class)
    class Commands {
        val requests = mutableListOf<Pair<BluetoothDevice, List<Int>>>()
        var denied = false
        var closes = 0

        @Implementation fun setPreferredPhy(device: BluetoothDevice, tx: Int, rx: Int, option: Int) {
            if (denied) throw SecurityException()
            requests.add(device to listOf(tx, rx, option))
        }

        @Implementation fun close() { closes++ }
        @Implementation fun connect(device: BluetoothDevice, auto: Boolean): Boolean =
            error("The CoC is already connected")
        @Implementation fun addService(service: BluetoothGattService): Boolean =
            error("No GATT services are required")
    }

    private val app = RuntimeEnvironment.getApplication()
    private val manager = requireNotNull(app.getSystemService(BluetoothManager::class.java))
    private val radio = Shadow.extract<Radio>(manager)
    private val adapter = requireNotNull(manager.adapter)
    private val device = adapter.getRemoteDevice("02:00:00:00:00:01")
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val reports = mutableListOf<Pair<Int, Boolean>>()
    private val control = CodedProviderPhy(app, main, device) { coding, success ->
        assertSame(main.looper, Looper.myLooper())
        reports.add(coding to success)
    }

    @Before fun setup() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        radio.replay = device
    }

    @After fun cleanup() {
        control.close()
        radio.pause?.countDown()
    }

    private fun server(): Commands {
        val value = Shadow.newInstanceOf(BluetoothGattServer::class.java)
        radio.server = value
        return Shadow.extract(value)
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            loop.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("No PHY transition. Reports $reports")
    }

    private fun openBeforePeer(): BluetoothGattServerCallback {
        radio.replay = null
        control.request(2)
        assertTrue(radio.started.await(3, TimeUnit.SECONDS))
        val worker = requireNotNull(radio.registrationThread)
        worker.join(3000)
        assertFalse(worker.isAlive)
        loop.idle()
        return radio.callbacks.single()
    }

    @Test fun providerSetsRangeAfterActivationEvenWithoutNegotiatedHints() {
        val server = server()
        val link = CodedLink(app, main, true, java.util.UUID.randomUUID(), {}, {}, { _, _ -> fail() })
        link.use {
            org.robolectric.util.ReflectionHelpers.setField(link, "provider", control)
            link.peerCoding(2)
            loop.idle()
            assertTrue(radio.callbacks.isEmpty())
            link.activate(false, { error("Legacy peer") }, {})
            await { reports.isNotEmpty() }
            assertEquals(8 to true, reports.single())
            assertEquals(PHY_OPTION_S8, server.requests.single().second.last())
        }
        assertEquals(1, server.closes)
    }

    @Test fun admissionStartsProviderBeforeActivationAndLaterHintsCannotDuplicateIt() {
        val server = server()
        CodedLink(app, main, true, java.util.UUID.randomUUID(), {}, {}, { _, _ -> fail() }).use { link ->
            org.robolectric.util.ReflectionHelpers.setField(link, "provider", control)
            link.admitted()
            await { reports.isNotEmpty() }
            assertEquals(8 to true, reports.single())
            assertEquals(PHY_OPTION_S8, server.requests.single().second.last())
            link.activate(true, { error("Provider does not send hints") }, {})
            link.peerCoding(2)
            loop.idleFor(Duration.ofSeconds(15))
            assertEquals(1, radio.callbacks.size)
            assertEquals(1, server.requests.size)
        }
        assertEquals(1, server.closes)
    }

    @Test fun cancellationBeforeQueuedAdmissionDoesNotOpenAGattServer() {
        CodedLink(app, main, true, java.util.UUID.randomUUID(), {}, {}, { _, _ -> fail() }).use { link ->
            org.robolectric.util.ReflectionHelpers.setField(link, "provider", control)
            link.admitted()
        }
        loop.idleFor(Duration.ofSeconds(15))
        assertTrue(radio.callbacks.isEmpty())
        assertTrue(reports.isEmpty())
    }

    @Test fun activationAndLegacyHintsShareOneRangeRequest() {
        val server = server()
        radio.replay = null
        val release = CountDownLatch(1)
        radio.pause = release
        control.request(8)
        assertTrue(radio.started.await(3, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), radio.registrationThread)
        radio.callbacks.single().onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED)
        loop.idle()
        assertTrue(server.requests.isEmpty())
        control.request(2)
        release.countDown()
        await { reports.isNotEmpty() }
        assertEquals(8 to true, reports.single())
        assertEquals(device to listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8), server.requests.single())
        radio.callbacks.single().onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_SUCCESS)
        loop.idle()
        control.request(2)
        control.request(8)
        control.request(2)
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(1, radio.callbacks.size)
        assertEquals(1, server.requests.size)
        assertEquals(8 to true, reports.single())
    }

    @Test fun openedServerWaitsForMatchingPeerAndRequestsRangeOnlyOnce() {
        val server = server()
        val callback = openBeforePeer()
        val other = adapter.getRemoteDevice("02:00:00:00:00:02")
        callback.onConnectionStateChange(other, 0, BluetoothProfile.STATE_CONNECTED)
        callback.onConnectionStateChange(other, 0, BluetoothProfile.STATE_DISCONNECTED)
        control.request(8)
        loop.idleFor(Duration.ofSeconds(4))
        assertTrue(reports.isEmpty())
        assertTrue(server.requests.isEmpty())
        repeat(2) { callback.onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED) }
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(8 to true, reports.single())
        assertEquals(PHY_OPTION_S8, server.requests.single().second.last())
        assertEquals(1, radio.callbacks.size)
    }

    @Test fun missingPeerReplayKeepsBestEffortWithoutAssumingSuccessOrReopening() {
        val server = server()
        val callback = openBeforePeer()
        loop.idleFor(Duration.ofMillis(4_999))
        assertTrue(server.requests.isEmpty())
        loop.idleFor(Duration.ofMillis(1))
        assertEquals(PHY_OPTION_S8, server.requests.single().second.last())
        assertTrue(reports.isEmpty())
        loop.idleFor(Duration.ofSeconds(4))
        assertEquals(8 to false, reports.single())
        control.request(8)
        callback.onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED)
        loop.idleFor(Duration.ofMillis(999))
        assertEquals(1, server.requests.size)
        loop.idleFor(Duration.ofMillis(1))
        assertEquals(2, server.requests.size)
        assertEquals(PHY_OPTION_S8, server.requests.last().second.last())
        assertEquals(listOf(8 to false, 8 to true), reports)
        assertEquals(1, radio.callbacks.size)
    }

    @Test fun matchingPhyEventDuringFallbackDoesNotRepeatTheRequest() {
        val server = server()
        val callback = openBeforePeer()
        loop.idleFor(Duration.ofSeconds(5))
        callback.onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_SUCCESS)
        loop.idleFor(Duration.ofSeconds(10))
        assertEquals(8 to true, reports.single())
        assertEquals(1, server.requests.size)
        control.request(8)
        assertEquals(1, server.requests.size)
        assertEquals(1, radio.callbacks.size)
    }

    @Test fun noRegistrationHandleCannotLaunchOverlappingWorkers() {
        val server = server()
        val release = CountDownLatch(1)
        radio.pause = release
        control.request(2)
        assertTrue(radio.started.await(3, TimeUnit.SECONDS))
        loop.idleFor(Duration.ofSeconds(12))
        control.request(8)
        release.countDown()
        await { server.closes == 1 }
        assertEquals(1, radio.callbacks.size)
        assertTrue(server.requests.isEmpty())
        assertEquals(8 to false, reports.single())
    }

    @Test fun closedServerIgnoresLatePeerAndTimeoutAfterOpen() {
        val server = server()
        val callback = openBeforePeer()
        control.close()
        callback.onConnectionStateChange(device, 0, BluetoothProfile.STATE_CONNECTED)
        loop.idleFor(Duration.ofSeconds(20))
        assertTrue(reports.isEmpty())
        assertTrue(server.requests.isEmpty())
        assertEquals(1, server.closes)
    }

    @Test fun closeDuringRegistrationReleasesTheLateHandleWithoutIssuingARequest() {
        val server = server()
        val release = CountDownLatch(1)
        radio.pause = release
        control.request(8)
        assertTrue(radio.started.await(3, TimeUnit.SECONDS))
        control.close()
        release.countDown()
        await { server.closes == 1 }
        control.request(2)
        assertTrue(server.requests.isEmpty())
        assertTrue(reports.isEmpty())
    }

    @Test fun transientRejectionRetriesOnceOnFreshHandleAndIgnoresStaleCallbacks() {
        val old = server()
        control.request(8)
        await { reports.isNotEmpty() }
        val stale = radio.callbacks.single()
        val other = adapter.getRemoteDevice("02:00:00:00:00:02")
        stale.onPhyUpdate(other, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(8 to true, reports.single())
        val current = server()
        stale.onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(1, old.closes)
        control.request(2)
        loop.idleFor(Duration.ofMillis(4_999))
        assertEquals(1, radio.callbacks.size)
        loop.idleFor(Duration.ofMillis(1))
        await { reports.size == 2 }
        assertEquals(PHY_OPTION_S8, current.requests.single().second.last())
        stale.onPhyUpdate(device, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(listOf(8 to true, 8 to true), reports)
        val callback = radio.callbacks.last()
        callback.onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(8 to false, reports.last())
        assertEquals(1, current.closes)
        control.request(8)
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(2, radio.callbacks.size)
    }

    @Test fun invalidHintAndUnsupportedRadioDoNotRegister() {
        control.request(3)
        assertTrue(reports.isEmpty())
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        control.request(8)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        control.request(2)
        loop.idleFor(Duration.ofSeconds(5))
        assertEquals(8 to false, reports.single())
        assertTrue(radio.callbacks.isEmpty())
    }

    @Test fun emptyRegistrationRetriesOnceAndRecoversWithoutAnotherHint() {
        openBeforePeer()
        radio.replay = device
        val server = server()
        loop.idleFor(Duration.ofMillis(4_999))
        assertTrue(reports.isEmpty())
        assertEquals(1, radio.callbacks.size)
        loop.idleFor(Duration.ofMillis(1))
        await { reports.isNotEmpty() }
        assertEquals(8 to true, reports.single())
        assertEquals(PHY_OPTION_S8, server.requests.single().second.last())
        assertEquals(2, radio.callbacks.size)
    }

    @Test fun permissionRevokedDuringDelayPreventsRetry() {
        openBeforePeer()
        shadowOf(app).denyPermissions(BLUETOOTH_CONNECT)
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(8 to false, reports.single())
        assertEquals(1, radio.callbacks.size)
    }

    @Test fun registrationPermissionErrorDoesNotRetry() {
        radio.denied = true
        openBeforePeer()
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(8 to false, reports.single())
        assertEquals(1, radio.callbacks.size)
    }

    @Test fun revokedPermissionClosesServerWithoutRetry() {
        val server = server()
        server.denied = true
        control.request(8)
        await { reports.isNotEmpty() }
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(8 to false, reports.single())
        assertEquals(1, radio.callbacks.size)
        assertEquals(1, server.closes)
    }

    @Test fun explicitUnsupportedResponseDoesNotRetry() {
        val server = server()
        control.request(2)
        await { reports.isNotEmpty() }
        radio.callbacks.single().onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
        loop.idleFor(Duration.ofSeconds(15))
        assertEquals(listOf(8 to true, 8 to false), reports)
        assertEquals(1, radio.callbacks.size)
        assertEquals(1, server.closes)
    }

    @Test fun closeDropsQueuedRetryAndPendingCallbacks() {
        val server = server()
        control.request(2)
        await { reports.isNotEmpty() }
        radio.callbacks.single().onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_CONNECTION_CONGESTED)
        loop.idle()
        assertEquals(1, server.closes)
        control.close()
        loop.idleFor(Duration.ofSeconds(10))
        assertEquals(8 to true, reports.single())
        assertEquals(1, radio.callbacks.size)
        assertEquals(1, server.requests.size)
        assertEquals(1, server.closes)
    }
}
