package io.github.gys0821.wgni

import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWifiAwareManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AwareTest {
    private val app = RuntimeEnvironment.getApplication()
    private val start = Intent(app, LinkService::class.java)
        .putExtra("host", true).putExtra("code", PairCode.generate())

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
    }

    private fun enableAware() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        val wifi = shadowOf(manager)
        wifi.setAvailable(true)
        wifi.setSessionDetached(true)
        wifi.setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
        wifi.setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
    }

    @Test fun unsupportedDeviceCannotStart() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(activity.findViewById<Button>(R.id.toggle).isEnabled)
        assertEquals(app.getString(R.string.unsupported), activity.findViewById<TextView>(R.id.state).text)
        controller.pause().stop().destroy()
        val service = Robolectric.buildService(LinkService::class.java, start).create().startCommand(0, 1)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertNull(Link.provider)
        service.destroy()
    }

    @Test fun diagnosisSurvivesAwareLossUntilNextAttemptAndDoesNotShowExceptionText() {
        enableAware()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val diagnostic = activity.findViewById<TextView>(R.id.diagnostic)
        val code = PairCode.generate()
        Link.show(R.string.waiting, true, code)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(false)
        val detail = Fault.NETWORK_BIND.diagnostic(false, java.io.IOException("192.0.2.1 $code"))
        Link.show(Fault.NETWORK_BIND.message, diagnostic = detail)
        assertEquals("B · NETWORK_BIND · IOException", diagnostic.text.toString())
        assertEquals(View.VISIBLE, diagnostic.visibility)
        assertEquals(app.getString(R.string.bind_error), activity.findViewById<TextView>(R.id.state).text)
        assertNull(Link.code)
        assertFalse(activity.findViewById<Button>(R.id.toggle).isEnabled)
        Link.show(R.string.waiting, false)
        assertEquals(View.GONE, diagnostic.visibility)
        assertTrue(diagnostic.text.isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun unavailableServiceCannotOpenAHotspot() {
        enableAware()
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(false)
        val controller = Robolectric.buildService(LinkService::class.java, start).create().startCommand(0, 1)
        assertEquals(R.string.unavailable, Link.message)
        assertNull(Link.code)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test fun providerNeedsMobileData() {
        enableAware()
        val controller = Robolectric.buildService(LinkService::class.java, start).create().startCommand(0, 1)
        assertEquals(R.string.mobile, Link.message)
        assertNull(Link.provider)
        controller.destroy()
    }

    @Test fun providerTimesOutAndClearsCode() {
        enableAware()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
        val controller = Robolectric.buildService(LinkService::class.java, start).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.string.waiting, Link.message)
        assertEquals(start.getStringExtra("code"), Link.code)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(121))
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertEquals(R.string.timeout, Link.message)
        assertNull(Link.code)
        assertNull(Link.provider)
        controller.destroy()
    }
}
