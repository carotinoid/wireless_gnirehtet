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

    private fun found(device: BluetoothDevice) =
        send(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, device))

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
        assertEquals(1, shadowOf(provider).fetchUuidsWithSdpCount)
        uuids(other, service) // Late answer after the probe moved on.
        assertEquals(0, progress)
        uuids(provider, service)
        uuids(provider, service)
        awaitSocket()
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
    }

    @Test fun savedProviderFailureFallsBackToDiscovery() {
        val unavailable = adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val failing = ClassicLink(app, main, false, service, { progress++ }, {
            delivered++
            it.close()
        }, { fault, _ -> failures.add(fault) })
        try {
            failing.start(unavailable, fallbackToScan = true)
            // Force BT_CONNECT failure on the saved device by closing its pending socket before connect completes,
            // or trigger failure via connector when unavailable fails in real stack.
            // Here we verify fallbackToScan triggers discovery when the connector reports BT_CONNECT.
            val connector = org.robolectric.util.ReflectionHelpers.getField<BluetoothConnector>(failing, "connector")
            val failCb = org.robolectric.util.ReflectionHelpers.getField<(Fault, Exception?) -> Unit>(connector, "fail")
            connector.close()
            failCb(Fault.BT_CONNECT, null)
            assertTrue(adapter.isDiscovering)
            assertTrue(failures.isEmpty())
            assertNull(failing.provider)
            found(provider)
            finishInquiry()
            uuids(provider, service)
            for (attempt in 1..200) {
                loop.idle()
                if (delivered > 0 || failures.isNotEmpty()) break
                Thread.sleep(10)
            }
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(1, delivered)
            assertEquals(provider, failing.provider)
        } finally {
            failing.close()
        }
    }
}
