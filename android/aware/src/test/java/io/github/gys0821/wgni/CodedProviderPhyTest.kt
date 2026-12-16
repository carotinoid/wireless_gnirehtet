package io.github.gys0821.wgni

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
        var registrationThread: Thread? = null

        @Implementation fun openGattServer(context: Context, callback: BluetoothGattServerCallback): BluetoothGattServer? {
            registrationThread = Thread.currentThread()
            callbacks.add(callback)
            started.countDown()
            pause?.await(3, TimeUnit.SECONDS)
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

    @Test fun latestRequestWinsDuringRegistrationAndRateLimit() {
        val server = server()
        val release = CountDownLatch(1)
        radio.pause = release
        control.request(2)
        assertTrue(radio.started.await(3, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), radio.registrationThread)
        control.request(8)
        release.countDown()
        await { reports.isNotEmpty() }
        assertEquals(8 to true, reports.single())
        assertEquals(device to listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8), server.requests.single())
        radio.callbacks.single().onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_SUCCESS)
        loop.idle()
        control.request(2)
        control.request(8)
        control.request(2)
        loop.idleFor(Duration.ofMillis(4_999))
        assertEquals(1, server.requests.size)
        loop.idleFor(Duration.ofMillis(1))
        assertEquals(1, radio.callbacks.size)
        assertEquals(device to listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S2), server.requests.last())
        assertEquals(listOf(8 to true, 2 to true), reports)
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

    @Test fun missingCallbackCannotAttributeAStaleRejectionToTheNewPreference() {
        val old = server()
        control.request(8)
        await { reports.isNotEmpty() }
        val stale = radio.callbacks.single()
        val other = adapter.getRemoteDevice("02:00:00:00:00:02")
        stale.onPhyUpdate(other, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(8 to true, reports.single())
        val current = server()
        control.request(2)
        loop.idleFor(Duration.ofSeconds(5))
        await { reports.size == 2 }
        assertEquals(1, old.closes)
        stale.onPhyUpdate(device, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(listOf(8 to true, 2 to true), reports)
        val callback = radio.callbacks.last()
        callback.onPhyUpdate(device, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_FAILURE)
        loop.idle()
        assertEquals(2 to false, reports.last())
        assertEquals(1, current.closes)
    }

    @Test fun unsupportedRadioAndMissingPermissionDoNotRegisterOrRequestPermission() {
        control.request(3)
        assertTrue(reports.isEmpty())
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        control.request(8)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        shadowOf(app).denyPermissions(BLUETOOTH_CONNECT)
        control.request(2)
        loop.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(8 to false, 2 to false), reports)
        assertTrue(radio.callbacks.isEmpty())
    }

    @Test fun failedRegistrationAndRevokedPermissionDoNotLeaveAnOpenServer() {
        control.request(2)
        await { reports.isNotEmpty() }
        assertEquals(2 to false, reports.single())
        val server = server()
        server.denied = true
        control.request(8)
        loop.idleFor(Duration.ofSeconds(5))
        await { reports.size == 2 }
        assertEquals(8 to false, reports.last())
        assertEquals(1, server.closes)
    }

    @Test fun closeDropsQueuedChangesAndPendingCallbacks() {
        val server = server()
        control.request(2)
        await { reports.isNotEmpty() }
        control.request(8)
        radio.callbacks.single().onPhyUpdate(device, PHY_LE_1M, PHY_LE_1M, BluetoothGatt.GATT_SUCCESS)
        control.close()
        loop.idleFor(Duration.ofSeconds(10))
        assertEquals(2 to true, reports.single())
        assertEquals(1, server.requests.size)
        assertEquals(1, server.closes)
    }
}
