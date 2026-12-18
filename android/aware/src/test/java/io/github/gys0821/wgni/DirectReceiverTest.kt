package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.net.Inet6Address
import java.net.InetAddress
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AwareTest.Messages::class])
class DirectReceiverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val secret = PairCode.generate()
    private val stages = mutableListOf<Stage>()
    private val failures = mutableListOf<Fault?>()
    private val networks = mutableListOf<Network?>()
    private val channels = mutableListOf<List<Int>>()
    private val transfer = Transfer(protect = { false }, establish = { null }, enhanced = true,
        window = 17, active = {}, failure = { _, _ -> })

    private fun receiver(method: Transport, resume: BluetoothDevice? = null) =
        DirectReceiver(app, main, method, secret, true, resume,
            stage = { stages.add(it) }, frequencies = { channels.add(it) },
            open = { networks.add(it); transfer }, failed = { _, fault, _ -> failures.add(fault) })

    @After fun cleanup() {
        transfer.close()
        loop.idle()
    }

    private fun aware(): DirectReceiver {
        shadowOf(app).grantPermissions(NEARBY_WIFI_DEVICES)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2))
        }
        return receiver(Transport.AWARE).also { it.start(); loop.idle() }
    }

    @Test fun cannotDowngradeOrReuseFailedAwareAttempt() {
        aware().use { receiver ->
            val link = getField<AwareLink>(receiver, "link")
            val ready = getField<(Network, Inet6Address, Inet6Address) -> Unit>(link, "ready")
            val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java)?.activeNetwork)
            val address = InetAddress.getByName("::1") as Inet6Address
            ready(network, address, address)
            setField(link, "enhanced", true)
            ready(network, address, address)
            getField<(Fault) -> Unit>(link, "disconnected")(Fault.DATA_LOST)
            assertEquals(listOf(Fault.WINDOW_CHANGED), failures)
            assertTrue(networks.isEmpty())
        }
    }

    @Test fun awareForwardsOneEnhancedNetworkAndStopsReportingAfterLoss() {
        // Exercise radio handoff without starting a real TCP connection.
        transfer.close()
        aware().use { receiver ->
            val link = getField<AwareLink>(receiver, "link")
            assertEquals(secret, getField<String>(link, "code"))
            val ready = getField<(Network, Inet6Address, Inet6Address) -> Unit>(link, "ready")
            val report = getField<(List<Int>) -> Unit>(link, "frequencies")
            val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java)?.activeNetwork)
            val address = InetAddress.getByName("::1") as Inet6Address
            setField(link, "enhanced", true)
            getField<() -> Unit>(link, "waitingReply")()
            getField<() -> Unit>(link, "progress")()
            report(listOf(5180))
            repeat(2) { ready(network, address, address) }
            getField<(Fault) -> Unit>(link, "disconnected")(Fault.DATA_LOST)
            report(listOf(2412))
            assertEquals(listOf(network), networks)
            assertEquals(listOf(Stage.REPLY, Stage.PATH, Stage.TRANSFER), stages)
            assertEquals(listOf(listOf(5180)), channels)
            assertEquals(listOf(Fault.DATA_LOST), failures)
        }
    }

    @Test fun resumedClassicUsesSuppliedSecretAndSkipsInquiry() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
        receiver(Transport.CLASSIC, device).use { receiver ->
            receiver.start()
            receiver.start()
            val link = getField<ClassicLink>(receiver, "link")
            assertEquals(BluetoothProtocol.serviceId(Transport.CLASSIC, secret, true),
                getField<java.util.UUID>(link, "service"))
            for (attempt in 1..200) {
                loop.idle()
                if (networks.isNotEmpty() || failures.isNotEmpty()) break
                Thread.sleep(10)
            }
            assertEquals(device, receiver.provider)
            assertFalse(adapter.isDiscovering)
            assertEquals(listOf(Stage.PATH, Stage.TRANSFER), stages)
            assertNull(networks.single())
            assertTrue(failures.isEmpty())
        }
    }
}
