package io.github.gys0821.wgni

import android.Manifest.permission.NEARBY_WIFI_DEVICES
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkRequest
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.time.Duration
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
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    shadows = [
        AwareTest.Messages::class,
        AwareChannelTimeoutTest.ChannelAwareShadow::class,
        AwareChannelTimeoutTest.CaptureConnectivityShadow::class
    ]
)
class AwareChannelTimeoutTest {
    @Implements(WifiAwareManager::class)
    class ChannelAwareShadow : ShadowWifiAwareManager() {
        var channelSupported = false

        @Implementation fun isSetChannelOnDataPathSupported(): Boolean = channelSupported
    }

    @Implements(ConnectivityManager::class)
    class CaptureConnectivityShadow : ShadowConnectivityManager() {
        val requests = mutableListOf<NetworkRequest>()

        @Implementation override fun requestNetwork(
            request: NetworkRequest,
            networkCallback: ConnectivityManager.NetworkCallback,
            handler: Handler,
            timeoutMs: Int
        ) {
            requests.add(request)
            super.requestNetwork(request, networkCallback, handler, timeoutMs)
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val peer get() = ReflectionHelpers.callConstructor(PeerHandle::class.java, from(Int::class.java, 42))

    private fun prepareAware(host: Boolean, channelSupported: Boolean = false): CaptureConnectivityShadow {
        shadowOf(app).grantPermissions(NEARBY_WIFI_DEVICES)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        val awareShadow = Shadow.extract<ChannelAwareShadow>(manager)
        awareShadow.channelSupported = channelSupported
        awareShadow.setAvailable(true)
        awareShadow.setSessionDetached(true)
        awareShadow.setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
        if (host) {
            awareShadow.setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
        } else {
            awareShadow.setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2))
        }
        val cmShadow = Shadow.extract<CaptureConnectivityShadow>(
            requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        )
        cmShadow.requests.clear()
        return cmShadow
    }

    private fun newLink(
        host: Boolean,
        rediscovers: MutableList<Fault> = mutableListOf(),
        progressed: MutableList<Boolean> = mutableListOf()
    ): AwareLink = AwareLink(
        context = app,
        main = main,
        host = host,
        code = PairCode.generate(),
        frequencies = {},
        progress = { progressed.add(true) },
        waitingReply = {},
        rediscover = { rediscovers.add(it) },
        ready = { _, _, _ -> },
        fail = { fail("Unexpected fail: $it") },
        disconnected = { fail("Unexpected disconnect: $it") }
    )

    @Test fun delayedDiscoverySendStillAcceptsReplyAfterTransmitCompletes() {
        prepareAware(host = false)
        val rediscovers = mutableListOf<Fault>()
        val progressed = mutableListOf<Boolean>()
        newLink(host = false, rediscovers = rediscovers, progressed = progressed).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            val target = peer
            events.onServiceDiscovered(target, PeerProtocol.capability, emptyList())
            // Simulate 4.2s Doze / Discovery Window transmit latency before send completes.
            loop.idleFor(Duration.ofMillis(4_200))
            assertTrue(rediscovers.isEmpty())
            events.onMessageSendSucceeded(1)
            // Reply arrives 2s after transmit (6.2s total > old 5s limit) and still succeeds.
            loop.idleFor(Duration.ofMillis(2_000))
            assertTrue(rediscovers.isEmpty())
            events.onMessageReceived(target, PeerProtocol.reply(true))
            assertEquals(listOf(true), progressed)
            loop.idleFor(Duration.ofSeconds(10))
            assertTrue(rediscovers.isEmpty())
        }
    }

    @Test fun replyTimeoutCountsFiveSecondsAfterMessageSendSucceeded() {
        prepareAware(host = false)
        val rediscovers = mutableListOf<Fault>()
        newLink(host = false, rediscovers = rediscovers).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            events.onServiceDiscovered(peer, PeerProtocol.capability, emptyList())
            loop.idleFor(Duration.ofMillis(4_200))
            events.onMessageSendSucceeded(1)
            loop.idleFor(Duration.ofMillis(4_900))
            assertTrue(rediscovers.isEmpty())
            loop.idleFor(Duration.ofMillis(200))
            assertEquals(listOf(Fault.DISCOVERY_REPLY), rediscovers)
        }
    }

    @Test fun failedDiscoverySendRediscoversAfterShortGraceWindow() {
        prepareAware(host = false)
        val rediscovers = mutableListOf<Fault>()
        newLink(host = false, rediscovers = rediscovers).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            events.onServiceDiscovered(peer, PeerProtocol.capability, emptyList())
            loop.idleFor(Duration.ofMillis(4_200))
            events.onMessageSendFailed(1)
            loop.idleFor(Duration.ofMillis(1_900))
            assertTrue(rediscovers.isEmpty())
            loop.idleFor(Duration.ofMillis(200))
            assertEquals(listOf(Fault.DISCOVERY_SEND), rediscovers)
        }
    }

    @Test fun stuckDiscoverySendTimesOutAtTenSeconds() {
        prepareAware(host = false)
        val rediscovers = mutableListOf<Fault>()
        newLink(host = false, rediscovers = rediscovers).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            events.onServiceDiscovered(peer, PeerProtocol.capability, emptyList())
            loop.idleFor(Duration.ofMillis(9_900))
            assertTrue(rediscovers.isEmpty())
            loop.idleFor(Duration.ofMillis(200))
            assertEquals(listOf(Fault.DISCOVERY_REPLY), rediscovers)
        }
    }

    @Test fun receiverAppliesConfiguredChannelOnlyWhenSupportedAndNeverOnHost() {
        val prefs = app.getSharedPreferences("choices", 0)
        val cases = listOf(
            AwareChannel.AUTO to (0 to false),
            AwareChannel.PREFER_5GHZ to (5745 to false),
            AwareChannel.FORCE_5GHZ to (5745 to true),
            AwareChannel.PREFER_24GHZ to (2437 to false),
            AwareChannel.FORCE_24GHZ to (2437 to true)
        )
        for ((mode, expected) in cases) {
            prefs.edit().putString(AWARE_CHANNEL, mode.name).apply()
            val cm = prepareAware(host = false, channelSupported = true)
            newLink(host = false).use { link ->
                link.start()
                loop.idle()
                val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
                val target = peer
                events.onServiceDiscovered(target, PeerProtocol.capability, emptyList())
                events.onMessageReceived(target, PeerProtocol.reply(true))
                val spec = cm.requests.single().networkSpecifier as WifiAwareNetworkSpecifier
                assertEquals(expected.first, spec.channelFrequencyMhz)
                assertEquals(expected.second, spec.isChannelRequired)
            }
        }

        // Experimental override still sends the configured channel even when unsupported is reported.
        prefs.edit().putString(AWARE_CHANNEL, AwareChannel.FORCE_5GHZ.name).apply()
        val unsupportedCm = prepareAware(host = false, channelSupported = false)
        newLink(host = false).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            val target = peer
            events.onServiceDiscovered(target, PeerProtocol.capability, emptyList())
            events.onMessageReceived(target, PeerProtocol.reply(true))
            val spec = unsupportedCm.requests.single().networkSpecifier as WifiAwareNetworkSpecifier
            assertEquals(5745, spec.channelFrequencyMhz)
            assertTrue(spec.isChannelRequired)
        }

        // Publisher (host) never sets a channel request on its responder specifier.
        val hostCm = prepareAware(host = true, channelSupported = true)
        newLink(host = true).use { link ->
            link.start()
            loop.idle()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            events.onMessageReceived(peer, PeerProtocol.request(true))
            val spec = hostCm.requests.single().networkSpecifier as WifiAwareNetworkSpecifier
            assertEquals(0, spec.channelFrequencyMhz)
            assertFalse(spec.isChannelRequired)
        }
    }
}
