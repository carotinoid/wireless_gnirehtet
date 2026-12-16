package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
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

    private fun enableAware() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(true)
    }

    private fun permissionResult(vararg granted: String) {
        val prompt = shadowOf(activity).lastRequestedPermission
        val request = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", request.action)
        shadowOf(app).grantPermissions(*granted)
        val results = prompt.requestedPermissions.map { app.checkSelfPermission(it) }.toIntArray()
        activity.onRequestPermissionsResult(prompt.requestCode, prompt.requestedPermissions, results)
    }

    @Test fun autoIsOnlyForProvidersAndChoicesSurviveChangingRoles() {
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        activity.findViewById<Button>(R.id.receiver).performClick()
        assertEquals(app.getString(Transport.AWARE.label), selector.text)
        selector.performClick()
        val choices = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(3, choices.items.size)
        choices.clickOnItem(Transport.CLASSIC.ordinal)
        activity.findViewById<Button>(R.id.provider).performClick()
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        select(Transport.CODED)
        activity.findViewById<Button>(R.id.receiver).performClick()
        assertEquals(app.getString(Transport.CLASSIC.label), selector.text)
        activity.findViewById<Button>(R.id.provider).performClick()
        assertEquals(app.getString(Transport.CODED.label), selector.text)
    }

    @Test fun autoAsksForAvailableRadiosAndAcceptsOnlyAwareGrant() {
        enableAware()
        assertEquals(setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED), app.autoMethods(false))
        toggle.performClick()
        assertEquals(setOf(NEARBY_WIFI_DEVICES, BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult(NEARBY_WIFI_DEVICES)
        assertEquals(setOf(Transport.AWARE), app.autoMethods())
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("AUTO", intent.getStringExtra("transport"))
        assertNull(shadowOf(activity).nextStartedActivity)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        assertEquals(setOf(Transport.AWARE), app.autoMethods(false))
    }

    @Test fun decliningVisibilityKeepsCodedOnBluetoothOnlyProvider() {
        toggle.performClick()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("AUTO", intent.getStringExtra("transport"))
        assertTrue(intent.getBooleanExtra("skipClassic", false))
        assertTrue(ConnectionLog(app).entries().isEmpty())
    }

    @Test fun decliningVisibilityWithOnlyClassicStopsBeforeServiceStart() {
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        toggle.performClick()
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(app.getString(R.string.bt_visibility), state)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        controller.pause().resume()
        assertFalse(toggle.isEnabled)
        assertEquals(app.getString(R.string.auto_unavailable), state)
    }

    @Test fun autoShowsOfferedMethodsAndKeepsVisibilityControlWhileActive() {
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        val offered = activity.findViewById<TextView>(R.id.auto_methods)
        Link.transport = Transport.AUTO
        Link.offered = setOf(Transport.CLASSIC, Transport.CODED)
        Link.show(R.string.waiting, true, PairCode.generate())
        assertTrue(offered.isShown)
        assertTrue(offered.text.contains(app.getString(Transport.CLASSIC.label)))
        assertTrue(offered.text.contains(app.getString(Transport.CODED.label)))
        assertFalse(offered.text.contains(app.getString(Transport.AWARE.label)))
        assertTrue(renew.isShown)
        Link.show(R.string.switching, true)
        assertTrue(renew.isShown)
        Link.transport = Transport.CODED
        Link.show(R.string.active, true)
        assertTrue(renew.isShown)
        assertTrue(activity.findViewById<TextView>(R.id.transport).text.contains(app.getString(Transport.CODED.label)))
        Link.show(R.string.idle)
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        assertFalse(renew.isShown)
    }

    private fun selectSwitch() {
        val change = activity.findViewById<Button>(R.id.switch_transport)
        assertTrue(change.isShown)
        change.performClick()
        val choices = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(listOf(app.getString(Transport.AWARE.label), app.getString(Transport.CLASSIC.label)),
            choices.items.toList())
        choices.clickOnItem(1)
    }

    @Test fun liveSwitchRequiresGrantAndNeverReplacesTheRunningService() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult()
        assertTrue(changes.isEmpty())
        assertEquals(R.string.active, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun permittedSwitchPersistsOnlyAfterConnectionBecomesActive() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        assertEquals(listOf(Transport.CLASSIC), changes)
        assertNull(shadowOf(app).nextStartedService)
        val prefs = app.getSharedPreferences("choices", 0)
        Link.switchTransport = null
        Link.transport = Transport.CLASSIC
        Link.show(R.string.switching, false)
        assertEquals("AWARE", prefs.getString("transport", null))
        Link.show(R.string.active, false)
        assertEquals("CLASSIC", prefs.getString("transport", null))
    }

    @Test fun stalePermissionOrUnavailableMethodCannotSwitchAReceiver() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        Link.show(R.string.idle)
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        assertTrue(changes.isEmpty())
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        selectSwitch()
        assertTrue(changes.isEmpty())
        assertEquals(R.string.active, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun classicProviderWaitsForVisibilityAndStartsOnceAfterRecreation() {
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        select(Transport.AWARE)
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
        activity.findViewById<Button>(R.id.receiver).performClick()
        select(Transport.CLASSIC)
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
        enableAware()
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        assertEquals(setOf(Transport.CLASSIC, Transport.CODED), app.autoMethods())
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            assertTrue(transport.permissions(true).isEmpty())
            assertEquals(listOf(ACCESS_FINE_LOCATION), transport.permissions(false))
            assertNull(app.transportError(transport, true))
            assertEquals(R.string.bt_permission, app.transportError(transport, false))
        }
        shadowOf(location).setLocationEnabled(true)
        assertTrue(Transport.AWARE in app.autoMethods())
        assertNull(app.transportError(Transport.CODED, false))
        assertNull(app.transportError(Transport.CLASSIC, false))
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

    @Test fun fixedCodesStoresMultipleClassicProvidersAndKeepsThemOnCodeChange() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        val fixedCode = PairCode.generate()
        codes.save(false, fixedCode)
        assertFalse(codes.hasClassicProvider())
        assertNull(codes.readClassicProvider())
        try {
            codes.saveClassicProvider("not-a-mac")
            fail("Expected invalid MAC to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
        codes.saveClassicProvider("aa:bb:cc:dd:ee:ff", "Phone A")
        codes.saveClassicProvider("12:34:56:78:9a:bc", "Tablet A")
        assertTrue(codes.hasClassicProvider())
        assertEquals(2, codes.readClassicProviders().size)
        assertEquals("12:34:56:78:9A:BC", codes.readClassicProvider())
        assertEquals("Tablet A", codes.readSelectedClassicProvider()?.alias)

        // Selecting and renaming works independently.
        codes.selectClassicProvider("AA:BB:CC:DD:EE:FF")
        assertEquals("AA:BB:CC:DD:EE:FF", codes.readClassicProvider())
        codes.renameClassicProvider("AA:BB:CC:DD:EE:FF", "Main Phone")
        assertEquals("Main Phone", codes.readSelectedClassicProvider()?.alias)

        // Changing or forgetting the receiver fixed code must NOT clear saved Classic providers.
        codes.save(false, PairCode.generate())
        assertEquals(2, codes.readClassicProviders().size)
        assertEquals("AA:BB:CC:DD:EE:FF", codes.readClassicProvider())
        codes.forget(false)
        assertEquals(2, codes.readClassicProviders().size)

        // Removing the selected device falls back to the remaining device.
        codes.removeClassicProvider("AA:BB:CC:DD:EE:FF")
        assertEquals(1, codes.readClassicProviders().size)
        assertEquals("12:34:56:78:9A:BC", codes.readClassicProvider())
        codes.removeClassicProvider("12:34:56:78:9A:BC")
        assertFalse(codes.hasClassicProvider())
    }

    @Test fun classicFixedOptionsControlSavedReconnectAndSkipVisibility() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        codes.save(true, PairCode.generate())
        codes.save(false, PairCode.generate())
        ReflectionHelpers.setField(activity, "codes", codes)

        // Provider (A) + Fixed + Classic: skip-visibility option defaults to unchecked.
        select(Transport.CLASSIC)
        activity.findViewById<Button>(R.id.fixed).performClick()
        val panel = activity.findViewById<android.view.View>(R.id.classic_reconnect_controls)
        val checkbox = activity.findViewById<android.widget.CheckBox>(R.id.classic_saved)
        val hint = activity.findViewById<TextView>(R.id.classic_saved_hint)
        val deviceRow = activity.findViewById<android.view.View>(R.id.classic_device_row)
        val pick = activity.findViewById<Button>(R.id.classic_device_pick)
        assertEquals(android.view.View.VISIBLE, panel.visibility)
        assertEquals(android.view.View.GONE, deviceRow.visibility)
        assertEquals(app.getString(R.string.bt_skip_visibility), checkbox.text)
        assertEquals(app.getString(R.string.bt_skip_visibility_hint), hint.text)
        assertFalse(checkbox.isChecked)

        // Turning skip-visibility ON starts LinkService without ACTION_REQUEST_DISCOVERABLE.
        checkbox.performClick()
        assertTrue(checkbox.isChecked)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        toggle.performClick()
        assertNull(shadowOf(activity).nextStartedActivity)
        val providerIntent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", providerIntent.getStringExtra("transport"))
        assertTrue(providerIntent.getBooleanExtra("host", false))
        assertTrue(providerIntent.getBooleanExtra("fixed", false))

        // Receiver (B) + Fixed + Classic: shows empty state with Save action when no devices are saved.
        activity.findViewById<Button>(R.id.receiver).performClick()
        select(Transport.CLASSIC)
        assertEquals(android.view.View.VISIBLE, panel.visibility)
        assertEquals(android.view.View.GONE, checkbox.visibility)
        assertEquals(android.view.View.VISIBLE, deviceRow.visibility)
        assertEquals(android.view.View.GONE, pick.visibility)

        // Once Classic provider addresses are saved, checkbox and picker appear.
        codes.saveClassicProvider("12:34:56:78:9A:BC", "Work Phone")
        Link.show(R.string.idle)
        assertEquals(android.view.View.VISIBLE, checkbox.visibility)
        assertEquals(android.view.View.VISIBLE, pick.visibility)
        assertEquals("Work Phone (12:34:56:78:9A:BC)", pick.text)
        assertEquals(app.getString(R.string.bt_saved_connect), checkbox.text)
        assertEquals(app.getString(R.string.bt_saved_connect_hint), hint.text)
        assertTrue(checkbox.isChecked)

        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        toggle.performClick()
        val savedIntent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", savedIntent.getStringExtra("transport"))
        assertTrue(savedIntent.getBooleanExtra("savedClassic", false))

        // Unchecking disables savedClassic extra.
        checkbox.performClick()
        assertFalse(checkbox.isChecked)
        toggle.performClick()
        val scanIntent = requireNotNull(shadowOf(app).nextStartedService)
        assertFalse(scanIntent.getBooleanExtra("savedClassic", false))
    }
}
