package io.github.carotinoid.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClassicVisibilityTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val handler = Handler(Looper.getMainLooper())
    private val main = shadowOf(handler.looper)
    private val changes = mutableListOf<Boolean>()
    private val visibility = ClassicVisibility(app, handler) { changes.add(it) }

    @Before fun enableBluetooth() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    @After fun cleanup() = visibility.close()

    private fun mode(value: Int) = ReflectionHelpers.setField(shadowOf(adapter), "scanMode", value)

    @Test fun withoutScanGrantOnlyTheApprovedDurationCountsEvenIfTheAdapterLooksVisible() {
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(BLUETOOTH_SCAN))
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        visibility.refresh()
        assertEquals(listOf(false), changes)
        visibility.approval(90)
        assertTrue(visibility.estimated)
        main.idleFor(Duration.ofMillis(89_999))
        assertEquals(listOf(false, true), changes)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(false, true, false), changes)
        assertTrue(visibility.estimated)
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(BLUETOOTH_SCAN))
    }

    @Test fun decliningRenewalNeitherRevokesNorExtendsTheRemainingGrant() {
        visibility.approval(120)
        main.idleFor(Duration.ofSeconds(80))
        visibility.approval(Activity.RESULT_CANCELED)
        main.idleFor(Duration.ofSeconds(39))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofSeconds(1))
        visibility.approval(Activity.RESULT_CANCELED)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun renewalReplacesTheOldTimerAndCapsTheGrantAtFiveMinutes() {
        visibility.approval(30)
        main.idleFor(Duration.ofSeconds(25))
        visibility.approval(Int.MAX_VALUE)
        main.idleFor(Duration.ofSeconds(299))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun bluetoothOffCancelsTheGrantEvenWithoutScanPermission() {
        visibility.approval(120)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        visibility.refresh()
        assertFalse(visibility.estimated)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        visibility.refresh()
        assertTrue(visibility.estimated)
        assertEquals(listOf(true, false, false), changes)
    }

    @Test fun actualScanModeCanEndAnApprovedGrantEarly() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        // A fresh positive result takes precedence while the system updates its mode.
        visibility.approval(120)
        assertEquals(listOf(true), changes)
        assertTrue(visibility.estimated)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        visibility.refresh()
        assertFalse(visibility.estimated)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        visibility.refresh()
        assertEquals(listOf(true, true, false), changes)
    }

    @Test fun approvalRechecksTheAdapterAfterAnImmediateResumeEvenWithoutBroadcasts() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        visibility.approval(120)
        visibility.refresh()
        assertTrue(visibility.estimated)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(visibility.estimated)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun delayedAdapterConfirmationReplacesTheEstimateBeforeExpiry() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        visibility.approval(120)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(visibility.estimated)
        assertEquals(listOf(true, true), changes)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        main.idleFor(Duration.ofSeconds(15))
        assertEquals(listOf(true, true, false), changes)
    }

    @Test @Config(sdk = [30, 35])
    fun preexistingVisibilityIsPolledUntilItEnds() {
        if (android.os.Build.VERSION.SDK_INT >= 31) shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        visibility.refresh()
        main.idleFor(Duration.ofSeconds(15))
        mode(BluetoothAdapter.SCAN_MODE_CONNECTABLE)
        main.idleFor(Duration.ofSeconds(14))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun closingCancelsTheTimerAndIgnoresLateActivityResults() {
        val check = ReflectionHelpers.getField<Runnable>(visibility, "check")
        visibility.approval(60)
        assertTrue(handler.hasCallbacks(check))
        visibility.close()
        assertFalse(handler.hasCallbacks(check))
        main.idleFor(Duration.ofMinutes(5))
        visibility.refresh()
        visibility.approval(120)
        assertEquals(listOf(true), changes)
        assertFalse(handler.hasCallbacks(check))
    }
}
