package io.github.gys0821.wgni

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AwareTest.Messages::class])
class BluetoothCompanionTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val path = ShadowNetwork.newInstance(123)
    private val local = InetAddress.getByName("::1") as Inet6Address
    private val links = mutableListOf<BluetoothCompanion>()
    private val ready = mutableListOf<Boolean>()
    private val lost = mutableListOf<Boolean>()
    private val protectedSocket = AtomicReference<Socket>()

    private fun start(host: Boolean, code: String = "A".repeat(43), allow: Boolean = true):
        (Inet6Address) -> Unit {
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            if (host) setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
            else setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2))
        }
        val link = BluetoothCompanion(app, main, host, code, protect = {
            protectedSocket.set(it)
            allow && !host && shadowOf(path).isSocketBound(it) && !it.isConnected
        }, ready = {
            assertSame(path, it)
            ready.add(host)
        }, lost = { lost.add(host) })
        links.add(link)
        link.start()
        loop.idle()
        // Substitute only the Android data path callback. Real loopback sockets
        // carry the authenticated Bluetooth stream and the separate heartbeat.
        val aware = getField<AwareLink>(link, "aware")
        assertEquals(31419, getField<Int>(aware, "port"))
        assertTrue(getField<Boolean>(aware, "fixed"))
        val open = getField<(Network, Inet6Address, Inet6Address) -> Unit>(aware, "ready")
        return { open(path, local, it) }
    }

    private fun BluetoothCompanion.worker() = getField<ExecutorService>(this, "worker")
    private fun listener() = getField<AtomicReference<Closeable?>>(links.single(), "pending").get() as? ServerSocket

    @After fun cleanup() {
        links.forEach { it.close() }
        links.forEach { assertTrue(it.worker().awaitTermination(3, SECONDS)) }
        loop.idle()
    }

    private fun await(condition: () -> Boolean) {
        repeat(400) {
            loop.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Timed out. Ready $ready, lost $lost")
    }

    @Test fun existingBluetoothAndVpnSurviveHeartbeatsAndCompanionLoss() {
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val existing = requireNotNull(cm.activeNetwork)
        val vpn = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(vpn).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(vpn).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(existing, vpn)
        fun authenticate(socket: Socket, host: Boolean): PeerStream {
            socket.soTimeout = 3000
            return BluetoothProtocol.authenticate(PeerStream(socket), host, Transport.CODED,
                "ABCDEFGHJKLMNPQR", fixed = false, companion = true)
        }
        ServerSocket(0, 1, local).use { relay ->
            Socket(local, relay.localPort).use { client ->
                relay.accept().use { server ->
                    val provider = CompletableFuture.supplyAsync { authenticate(server, true) }
                    val b = authenticate(client, false)
                    val a = provider.get(3, SECONDS)
                    a.output.writeInt(10)
                    assertEquals(10, b.input.readInt())

                    // B's network callback can precede A's listener.
                    start(false, requireNotNull(b.companionCode))(local)
                    await { protectedSocket.get()?.isClosed == true }
                    start(true, requireNotNull(a.companionCode))(local)
                    await { ready.size == 2 }
                    assertTrue(shadowOf(path).boundSocketCount() >= 2)
                    repeat(3) { n ->
                        loop.idleFor(Duration.ofSeconds(20))
                        links.first().worker().submit {}.get(3, SECONDS)
                        loop.idle()
                        b.output.writeInt(n)
                        assertEquals(n, a.input.readInt())
                    }
                    assertEquals(listOf(false, true), ready.sorted())
                    assertTrue(lost.isEmpty())
                    links.last().close()
                    // Socket close runs on another thread. Let A stop answering
                    // before advancing B's virtual clock to the next pulse.
                    assertTrue(links.last().worker().awaitTermination(3, SECONDS))
                    loop.idleFor(Duration.ofSeconds(20))
                    await { lost == listOf(false) }
                    a.output.writeInt(42)
                    assertEquals(42, b.input.readInt())
                    assertEquals(existing, cm.activeNetwork)
                    assertNull(cm.boundNetworkForProcess)
                    assertTrue(requireNotNull(cm.getNetworkCapabilities(existing))
                        .hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                }
            }
        }
    }

    @Test fun mismatchedSecretsNeverReportReady() {
        start(true)(local)
        start(false, "B".repeat(43))(local)
        await { lost.size == 2 }
        loop.idleFor(Duration.ofMinutes(1))
        assertEquals(listOf(false, true), lost.sorted())
        assertTrue(ready.isEmpty())
    }

    @Test fun rejectsUnexpectedPeerBeforeSendingAnything() {
        start(true)(InetAddress.getByName("::2") as Inet6Address)
        await { listener()?.isBound == true }
        Socket(local, 31419).use {
            it.soTimeout = 3000
            await { lost == listOf(true) }
            assertEquals(-1, it.getInputStream().read())
        }
        assertTrue(ready.isEmpty())
    }

    @Test fun failedProtectionNeverConnectsOrRetries() {
        start(false, allow = false)(local)
        await { lost == listOf(false) }
        assertFalse(protectedSocket.get().isConnected)
        assertEquals(1, shadowOf(path).boundSocketCount())
        assertTrue(ready.isEmpty())
    }

    @Test fun setupTimeoutIgnoresLateNetworkCallback() {
        val open = start(false)
        loop.idleFor(Duration.ofSeconds(25))
        open(local)
        loop.idleFor(Duration.ofSeconds(60))
        assertEquals(listOf(false), lost)
        assertNull(protectedSocket.get())
        assertTrue(ready.isEmpty())
    }

    @Test fun cancellationUnblocksAcceptWithoutCallbacks() {
        start(true)(local)
        await { listener()?.isBound == true }
        val link = links.single()
        link.close()
        assertTrue(link.worker().awaitTermination(3, SECONDS))
        loop.idleFor(Duration.ofSeconds(60))
        assertTrue(ready.isEmpty())
        assertTrue(lost.isEmpty())
    }
}
