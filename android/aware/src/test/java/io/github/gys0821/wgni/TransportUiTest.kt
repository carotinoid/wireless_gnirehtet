package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import javax.crypto.KeyGenerator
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
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers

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

    private fun visibilityRequest(): Intent {
        assertNull(shadowOf(app).nextStartedService)
        val request = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE, request.action)
        assertEquals(300, request.getIntExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 0))
        assertFalse(request.hasExtra("code"))
        return request
    }

    @Test fun classicProviderWaitsForVisibilityAndStartsOnceAfterRecreation() {
        assertEquals(app.getString(Transport.AWARE.label), selector.text)
        assertFalse(toggle.isEnabled)
        select(Transport.CLASSIC)
        assertTrue(toggle.isEnabled)
        controller.recreate()
        assertEquals(app.getString(Transport.CLASSIC.label), selector.text)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        toggle.performClick()
        val request = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(request, 300, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        shadowOf(activity).receiveResult(request, 300, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertFalse(intent.hasExtra("device"))
        assertNotNull(PairCode.parse(intent.getStringExtra("code").orEmpty()))
        Link.transport = Transport.CLASSIC
        Link.show(R.string.waiting, true)
        assertFalse(selector.isEnabled)
        Link.show(R.string.idle)
        assertTrue(selector.isEnabled)
    }

    @Test fun fixedProviderKeepsTimerAcrossVisibilityConfirmation() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        codes.save(true, PairCode.generate())
        ReflectionHelpers.setField(activity, "codes", codes)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        select(Transport.CLASSIC)
        activity.findViewById<Button>(R.id.fixed).performClick()
        activity.findViewById<Button>(R.id.timer_managed).performClick()
        activity.findViewById<EditText>(R.id.timer_minutes).setText("30")
        activity.findViewById<EditText>(R.id.timer_pin).setText("00123456")
        toggle.performClick()
        val request = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(request, 120, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertTrue(intent.getBooleanExtra("fixed", false))
        assertEquals(30, intent.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(intent.hasExtra("code"))
        assertFalse(intent.hasExtra("relayPin"))
    }

    @Test fun classicProviderDecliningVisibilityLeavesSharingOff() {
        select(Transport.CLASSIC)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        toggle.performClick()
        val request = visibilityRequest()
        shadowOf(activity).receiveResult(request, Activity.RESULT_CANCELED, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(app.getString(R.string.bt_visibility), state)
        val failure = ConnectionLog(app).entries().single()
        assertEquals(LogEvent.FAILED, failure.event)
        assertEquals(Transport.CLASSIC, failure.transport)
        assertEquals(R.string.bt_visibility, failure.reason)
    }

    @Test fun alreadyDiscoverableProviderSkipsTheVisibilityRequest() {
        select(Transport.CLASSIC)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        toggle.performClick()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun renewVisibilityDoesNotRestartOrStopAnExistingSession() {
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        assertFalse(renew.isShown)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        Link.transport = Transport.CLASSIC
        Link.show(R.string.fixed_waiting, true, fixed = true)
        assertTrue(renew.isShown)
        renew.performClick()
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        assertEquals(R.string.fixed_waiting, Link.message)
        assertEquals(true, Link.provider)
        assertTrue(ConnectionLog(app).entries().isEmpty())
        renew.performClick()
        val request = visibilityRequest()
        Link.show(R.string.idle)
        shadowOf(activity).receiveResult(request, 300, null)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(Link.provider)
        assertFalse(renew.isShown)
    }

    @Test fun classicReceiverUsesOnlyTheCodeWithoutAPairedDeviceOrChooser() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        select(Transport.CLASSIC)
        activity.findViewById<Button>(R.id.receiver).performClick()
        val code = PairCode.generate()
        activity.findViewById<EditText>(R.id.code).setText(code)
        toggle.performClick()
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertFalse(intent.hasExtra("device"))
        assertEquals(code, intent.getStringExtra("code"))
        assertNull(shadowOf(activity).nextStartedActivity)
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
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN), Transport.CLASSIC.permissions(false))
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE), Transport.CLASSIC.permissions(true))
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
    fun android11OnlyBluetoothReceiversNeedLocation() {
        val location = requireNotNull(app.getSystemService(LocationManager::class.java))
        shadowOf(location).setLocationEnabled(false)
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            assertTrue(transport.permissions(true).isEmpty())
            assertEquals(listOf(ACCESS_FINE_LOCATION), transport.permissions(false))
            assertNull(app.transportError(transport, true))
            assertEquals(R.string.bt_permission, app.transportError(transport, false))
        }
        shadowOf(location).setLocationEnabled(true)
        assertNull(app.transportError(Transport.CODED, false))
        assertNull(app.transportError(Transport.CLASSIC, false))
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        ShadowVpnService.setPrepareResult(null)
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val intent = Intent(app, LinkService::class.java)
                .putExtra("transport", transport.name).putExtra("code", PairCode.generate())
            val service = Robolectric.buildService(LinkService::class.java, intent).create()
            try {
                service.startCommand(0, 1)
                assertEquals(false, Link.provider)
                assertEquals(transport, Link.transport)
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.get().foregroundServiceType)
            } finally {
                service.destroy()
            }
        }
    }
}
