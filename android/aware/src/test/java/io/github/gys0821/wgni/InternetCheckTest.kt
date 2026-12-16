package io.github.gys0821.wgni

import android.app.AlertDialog
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.os.Process
import android.widget.Button
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InternetCheckTest {
    private class Site(private val answer: () -> Int) : HttpsURLConnection(URL("https://test.invalid")) {
        val closed = CountDownLatch(1)
        override fun getResponseCode() = answer()
        override fun connect() = fail("Unexpected network I/O")
        override fun disconnect() = closed.countDown()
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates() = emptyArray<Certificate>()
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    @Test @Config(sdk = [30, 35])
    fun providerAcceptsValidatedCellularOrInternetVpnButReceiverRequiresItsOwnVpn() {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertFalse(caps.canProbe(true))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertTrue(caps.canProbe(true))
        assertFalse(caps.canProbe(false))

        shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        assertFalse(caps.canProbe(true))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertTrue(caps.canProbe(true))
        for (uid in listOf(Process.myUid() + 1, Process.myUid())) {
            ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(caps, "setOwnerUid",
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType!!, uid))
            assertEquals(uid == Process.myUid(), caps.canProbe(false))
        }
    }

    @Test @Config(sdk = [30, 35])
    fun providerAllowsVpnWithoutReportedUnderlayOrValidationAndRejectsBareWifi() {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        assertTrue(caps.canProbe(true))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertTrue(caps.canProbe(true))
        shadowOf(caps).removeTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertFalse(caps.canProbe(true))
        assertFalse(ProviderRoute(null).usable)
    }

    @Test fun onlyExpectedResponseSucceedsAndRequestNeverFollowsRedirects() {
        for (code in listOf(204, 200, 302, 500)) {
            val site = Site { code }
            val result = InternetProbe().run { site }
            assertEquals(if (code == 204) ProbeResult.OK else ProbeResult.UNEXPECTED, result)
            assertFalse(site.instanceFollowRedirects)
            assertFalse(site.useCaches)
            assertEquals("GET", site.requestMethod)
            assertTrue(site.connectTimeout in 1..5_000 && site.readTimeout in 1..5_000)
            assertEquals(0L, site.closed.count)
        }
    }

    @Test fun errorsReturnOnlyCategoriesAndReleaseResources() {
        assertEquals(ProbeResult.UNAVAILABLE, InternetProbe().run { null })
        for ((error, category) in listOf(
            UnknownHostException("private") to ProbeResult.DNS,
            SSLException("private") to ProbeResult.TLS,
            SocketTimeoutException("private") to ProbeResult.TIMEOUT,
            IOException("private") to ProbeResult.FAILED,
            SecurityException("private") to ProbeResult.FAILED
        )) {
            val site = Site { throw error }
            assertEquals(category, InternetProbe().run { site })
            assertEquals(0L, site.closed.count)
        }
    }

    @Test fun cancellationClosesAnInFlightCheck() {
        val probe = InternetProbe()
        val entered = CountDownLatch(1)
        lateinit var site: Site
        site = Site {
            entered.countDown()
            site.closed.await(3, SECONDS)
            204
        }
        val worker = thread { probe.run { site } }
        assertTrue(entered.await(3, SECONDS))
        probe.cancel()
        assertTrue(site.closed.await(3, SECONDS))
        worker.join(3000)
        assertFalse(worker.isAlive)
    }

    @Test fun confirmedCheckWithoutVpnReportsOnceAndRestoresButton() {
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val activity = controller.get()
        val cm = requireNotNull(activity.getSystemService(ConnectivityManager::class.java))
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), ShadowNetworkCapabilities.newInstance())
        val button = Button(activity)
        val results = mutableListOf<ProbeResult>()
        val probe = InternetCheck(activity, button) { result, _ -> results.add(result) }
        val main = shadowOf(Looper.getMainLooper())
        try {
            Link.show(R.string.active, false)
            probe.start(false)
            assertTrue(results.isEmpty())
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            for (i in 1..150) {
                main.idle()
                if (results.isNotEmpty()) break
                Thread.sleep(10)
            }
            assertEquals(listOf(ProbeResult.UNAVAILABLE), results)
            assertTrue(button.isEnabled)
            assertEquals(activity.getString(R.string.check_internet), button.text)
        } finally {
            probe.cancel()
            Link.show(R.string.idle)
            controller.pause().stop().destroy()
        }
    }

    @Test fun dismissAndSessionEndPreventChecks() {
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val button = Button(controller.get())
        val probe = InternetCheck(controller.get(), button) { _, _ -> fail("No result expected") }
        val main = shadowOf(Looper.getMainLooper())
        try {
            Link.show(R.string.active, false)
            probe.start(false)
            val first = ShadowAlertDialog.getLatestAlertDialog()
            first.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            main.idle()
            assertFalse(first.isShowing)
            assertTrue(button.isEnabled)
            probe.start(false)
            val second = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(second.isShowing)
            Link.show(R.string.idle)
            second.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertTrue(button.isEnabled)
            Link.show(R.string.active, true)
            probe.start(true)
            val third = ShadowAlertDialog.getLatestAlertDialog()
            probe.cancel()
            main.idle()
            assertFalse(third.isShowing)
        } finally {
            probe.cancel()
            Link.show(R.string.idle)
            controller.pause().stop().destroy()
        }
    }
}
