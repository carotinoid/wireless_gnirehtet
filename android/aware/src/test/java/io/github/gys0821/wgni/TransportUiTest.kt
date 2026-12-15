package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransportUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val controller = Robolectric.buildActivity(MainActivity::class.java)
    private val activity get() = controller.get()
    private val selector get() = activity.findViewById<Button>(R.id.transport_picker)
    private val toggle get() = activity.findViewById<Button>(R.id.toggle)
    private val state get() = activity.findViewById<TextView>(R.id.state).text

    @Before fun setUp() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        controller.setup()
    }

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
    }

    private fun select(transport: Transport) {
        selector.performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(transport.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun classicWorksWithoutAwareAndRemainsSelected() {
        assertEquals(app.getString(Transport.AWARE.label), selector.text)
        assertFalse(toggle.isEnabled)
        select(Transport.CLASSIC)
        assertTrue(toggle.isEnabled)
        controller.recreate()
        assertEquals(app.getString(Transport.CLASSIC.label), selector.text)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        toggle.performClick()
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertFalse(intent.hasExtra("device"))
        assertNotNull(PairCode.parse(intent.getStringExtra("code").orEmpty()))
        Link.transport = Transport.CLASSIC
        Link.show(R.string.waiting, true)
        assertFalse(selector.isEnabled)
        Link.show(R.string.idle)
        assertTrue(selector.isEnabled)
    }

    @Test fun classicReceiverSelectsOnlyPairedDevicesAndDoesNotSaveTheirAddresses() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        ShadowVpnService.setPrepareResult(null)
        select(Transport.CLASSIC)
        activity.findViewById<Button>(R.id.receiver).performClick()
        val code = PairCode.generate()
        activity.findViewById<EditText>(R.id.code).setText(code)
        toggle.performClick()
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(app.getString(R.string.bt_pair_first), state)
        val failure = ConnectionLog(app).entries().single()
        assertEquals(LogEvent.FAILED, failure.event)
        assertEquals(Transport.CLASSIC, failure.transport)
        assertEquals(R.string.bt_pair_first, failure.reason)
        val a = adapter.getRemoteDevice("22:33:44:55:66:77")
        shadowOf(a).setName("Provider")
        val le = adapter.getRemoteDevice("22:33:44:55:66:88")
        shadowOf(le).setType(BluetoothDevice.DEVICE_TYPE_LE)
        shadowOf(adapter).setBondedDevices(setOf(a, le))
        toggle.performClick()
        val choices = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(choices.items.single().contains(a.address))
        choices.clickOnItem(0)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertEquals(a.address, intent.getStringExtra("device"))
        assertEquals(code, intent.getStringExtra("code"))
        assertFalse(app.getSharedPreferences("choices", Context.MODE_PRIVATE).all.containsValue(a.address))
    }

    @Test @Config(qualifiers = "ko-rKR")
    fun longRangeSessionShowsKoreanTransportRoleAndCodeMode() {
        select(Transport.CODED)
        assertEquals("장거리 블루투스 LE", selector.text)
        assertTrue(activity.findViewById<TextView>(R.id.transport_intro).text.contains("LE Coded PHY"))
        Link.transport = Transport.CODED
        Link.show(R.string.active, false, fixed = true)
        val header = activity.findViewById<TextView>(R.id.transport).text
        assertTrue(header.contains("장거리 블루투스 LE"))
        assertTrue(header.contains("수신 기기"))
        assertTrue(header.contains("고정 코드"))
        assertFalse(selector.isShown)
    }

    @Test fun longRangeRequiresCodedPhyAndExtendedAdvertisingWithoutFallback() {
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        select(Transport.CODED)
        assertFalse(toggle.isEnabled)
        assertEquals(app.getString(R.string.coded_unsupported), state)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        shadowOf(adapter).setIsLeExtendedAdvertisingSupported(false)
        controller.pause().resume()
        assertFalse(toggle.isEnabled)
        shadowOf(adapter).setIsLeExtendedAdvertisingSupported(true)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        controller.pause().resume()
        assertEquals(app.getString(R.string.bt_disabled), state)
        assertFalse(toggle.isEnabled)
    }

    @Test fun longRangeAdvertisesOnlyOnAAndScansOnlyOnB() {
        select(Transport.CODED)
        assertTrue(toggle.isEnabled)
        toggle.performClick()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN), Transport.CODED.permissions(false))
        assertEquals(listOf(BLUETOOTH_CONNECT), Transport.CLASSIC.permissions(false))
        assertEquals(listOf(NEARBY_WIFI_DEVICES), Transport.AWARE.permissions(false))
        assertNull(shadowOf(app).nextStartedService)
        activity.onRequestPermissionsResult(1, arrayOf(BLUETOOTH_CONNECT), intArrayOf(PackageManager.PERMISSION_DENIED))
        val failure = ConnectionLog(app).entries().single()
        assertEquals(Transport.CODED, failure.transport)
        assertEquals(R.string.bt_permission, failure.reason)
    }

    // Robolectric 4.14 shadows this API 26 capability only on API 34 and later.
    @Implements(BluetoothAdapter::class)
    class CodedAdapter : ShadowBluetoothAdapter() {
        @Implementation override fun isLeCodedPhySupported() = true
    }

    @Test @Config(sdk = [30], shadows = [CodedAdapter::class])
    fun android11OnlyBleReceiverNeedsLocationForBluetooth() {
        val location = requireNotNull(app.getSystemService(LocationManager::class.java))
        shadowOf(location).setLocationEnabled(false)
        assertTrue(Transport.CLASSIC.permissions(false).isEmpty())
        assertTrue(Transport.CODED.permissions(true).isEmpty())
        assertNull(app.transportError(Transport.CODED, true))
        assertEquals(R.string.bt_permission, app.transportError(Transport.CODED, false))
        shadowOf(location).setLocationEnabled(true)
        assertNull(app.transportError(Transport.CODED, false))
        assertEquals(listOf(ACCESS_FINE_LOCATION), Transport.CODED.permissions(false))
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        ShadowVpnService.setPrepareResult(null)
        val intent = Intent(app, LinkService::class.java)
            .putExtra("transport", "CODED").putExtra("code", PairCode.generate())
        val service = Robolectric.buildService(LinkService::class.java, intent).create()
        try {
            service.startCommand(0, 1)
            assertEquals(false, Link.provider)
            assertEquals(Transport.CODED, Link.transport)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.get().foregroundServiceType)
        } finally {
            service.destroy()
        }
    }
}
