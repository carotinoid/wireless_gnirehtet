package io.github.gys0821.wgni

import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35], shadows = [TestNetworkRequestTest.Connections::class])
class TestNetworkRequestTest {
    private val app = RuntimeEnvironment.getApplication()
    private val cm = Shadow.extract<Connections>(app.getSystemService(ConnectivityManager::class.java))
    private val path = ShadowNetwork.newInstance(224)
    private var losses = 0
    private val request = TestNetworkRequest(app) { losses++ }

    @Implements(ConnectivityManager::class)
    class Connections {
        lateinit var callback: ConnectivityManager.NetworkCallback
        lateinit var filter: NetworkRequest
        var releases = 0
        @Implementation fun requestNetwork(request: NetworkRequest, listener: ConnectivityManager.NetworkCallback) {
            filter = request
            callback = listener
        }
        @Implementation fun unregisterNetworkCallback(listener: ConnectivityManager.NetworkCallback) {
            assertSame(callback, listener)
            releases++
        }
    }

    private fun deliver(iface: String, vpn: Boolean = false) {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(7)
        if (vpn) shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        cm.callback.onAvailable(path)
        cm.callback.onCapabilitiesChanged(path, caps)
        cm.callback.onLinkPropertiesChanged(path, LinkProperties().also { it.interfaceName = iface })
    }

    @Test fun onlyMatchingLocalNetworkIsKeptUntilLost() {
        val result = request.acquire("testtun42") {
            val filter = cm.filter.toString()
            assertTrue(filter, filter.contains("testtun42"))
            assertFalse(filter, filter.contains("INTERNET"))
            assertFalse(filter, filter.contains("TRUSTED"))
            deliver("testtun42")
            true
        }
        assertEquals(path, result)
        assertEquals(0, cm.releases)
        cm.callback.onLost(path)
        cm.callback.onLost(path)
        request.close()
        assertEquals(1, cm.releases)
        assertEquals(1, losses)
    }

    @Test fun ignoresOtherTestInterfacesAndNeverAcceptsVpnItself() {
        assertThrows(IOException::class.java) {
            request.acquire("testtun42") { deliver("testtun43"); true }
        }
        assertEquals(1, cm.releases)
        val other = TestNetworkRequest(app) { losses++ }
        assertThrows(IOException::class.java) {
            other.acquire("testtun42") { deliver("testtun42", vpn = true); true }
        }
        assertEquals(2, cm.releases)
        assertThrows(IllegalArgumentException::class.java) {
            TestNetworkRequest(app) {}.acquire("wlan0") { error("unexpected setup") }
        }
    }

    @Test fun cancellationWakesWaitingWorkerAndIgnoresLateCallbacks() {
        val activated = CountDownLatch(1)
        val worker = CompletableFuture.supplyAsync {
            runCatching { request.acquire("testtun0") { activated.countDown(); true } }.isFailure
        }
        assertTrue(activated.await(2, TimeUnit.SECONDS))
        request.close()
        assertTrue(worker.get(2, TimeUnit.SECONDS))
        deliver("testtun0")
        cm.callback.onLost(path)
        assertEquals(1, cm.releases)
        assertEquals(0, losses)
    }

    // Mirror the public system-SDK overloads behind the UserService boundary.
    // Neither an arbitrary network name nor a shell command can be supplied.
    class TestManager(val fd: ParcelFileDescriptor) {
        var token: IBinder? = null
        fun createTunInterface(addresses: Array<LinkAddress>): TestManager {
            assertEquals("192.0.2.1/30", addresses.single().toString())
            return this
        }
        fun getInterfaceName() = "testtun23"
        fun getFileDescriptor() = fd
        fun setupTestNetwork(iface: String, owner: IBinder) {
            assertEquals(getInterfaceName(), iface)
            token = owner
        }
    }

    @Test fun shellLinkChecksBothCallerAndOwnerAndReleasesDescriptor() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        write.close()
        val manager = TestManager(read)
        val wrapper = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == "test_network") manager else super.getSystemService(name)
        }
        val server = TestLinkService(wrapper)
        val token = Binder()
        try {
            ShadowBinder.setCallingUid(app.applicationInfo.uid + 7)
            assertThrows(SecurityException::class.java) { server.open(token) }
            ShadowBinder.setCallingUid(app.applicationInfo.uid)
            val result = server.open(token)
            assertEquals("testtun23", result.getString("iface"))
            assertTrue(result.containsKey("tun"))
            assertNull(manager.token)
            assertThrows(IllegalStateException::class.java) { server.activate(Binder()) }
            assertTrue(server.activate(token))
            assertSame(token, manager.token)
            server.close(Binder())
            assertTrue(read.fileDescriptor.valid())
            server.close(token)
            assertFalse(read.fileDescriptor.valid())
            server.close(token)
        } finally {
            ShadowBinder.reset()
            read.close()
        }
    }
}
