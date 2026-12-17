@file:Suppress("DEPRECATION")

package io.github.gys0821.wgni

import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Process
import java.util.Locale
import org.json.JSONObject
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AppConnectivityTest.Networks::class])
class AppConnectivityTest {
    // Real Android can expose a working VPN and no legacy NetworkInfo at once.
    @Implements(ConnectivityManager::class)
    class Networks {
        var current: Network? = ShadowNetwork.newInstance(41)
        var caps: NetworkCapabilities? = null
        var info: NetworkInfo? = null
        var denyLegacy = false
        var denyCaps = false

        @Implementation fun getActiveNetwork() = current
        @Implementation fun getActiveNetworkInfo(): NetworkInfo? {
            if (denyLegacy) throw SecurityException("private detail")
            return info
        }
        @Implementation fun getNetworkCapabilities(network: Network): NetworkCapabilities? {
            if (denyCaps) throw SecurityException("private detail")
            return caps.takeIf { current == network }
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val networks = Shadow.extract<Networks>(cm)
    private val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED)

    @Test @Config(sdk = [30, 35])
    fun vpnValidationAndLegacyConnectivityCanDisagree() {
        val caps = ShadowNetworkCapabilities.newInstance()
        networks.caps = caps
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(caps, "setOwnerUid",
            from(Int::class.javaPrimitiveType!!, Process.myUid()))
        val early = AppConnectivity(CompanionState.STARTING, vpn = true, internet = true,
            validated = false, legacyConnected = false)
        assertEquals(early, AppConnectivity.read(cm, CompanionState.STARTING))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val ready = early.copy(state = CompanionState.ACTIVE, validated = true)
        assertEquals(ready, AppConnectivity.read(cm, CompanionState.ACTIVE))
        networks.info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
        assertEquals(ready.copy(legacyConnected = true), AppConnectivity.read(cm, CompanionState.ACTIVE))
        networks.denyLegacy = true
        assertEquals(ready.copy(legacyConnected = null), AppConnectivity.read(cm, CompanionState.ACTIVE))
    }

    @Test fun otherNetworksAndFailedReadsNeverSupplyOurVpnFlags() {
        val caps = ShadowNetworkCapabilities.newInstance()
        networks.caps = caps
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(caps, "setOwnerUid",
            from(Int::class.javaPrimitiveType!!, Process.myUid() + 1))
        val detached = AppConnectivity(vpn = false, legacyConnected = false)
        assertEquals(detached, AppConnectivity.read(cm, CompanionState.OFF))
        networks.denyCaps = true
        assertEquals(detached.copy(vpn = null), AppConnectivity.read(cm, CompanionState.OFF))
        networks.current = null
        assertEquals(detached, AppConnectivity.read(cm, CompanionState.OFF))
    }

    @Test fun historyAcceptsOnlyKnownStatusValuesAndKeepsOlderSnapshotsIntact() {
        assertFalse(active.json().has("apps"))
        assertEquals(active, Snapshot.read(active.json()))
        for (state in CompanionState.entries) {
            val snapshot = active.copy(apps = AppConnectivity(state, true, true, null, false))
            assertEquals(snapshot, Snapshot.read(JSONObject(snapshot.json().toString())))
            val old = snapshot.json()
            old.getJSONObject("apps").remove("mode")
            assertEquals(snapshot, Snapshot.read(old))
        }
        val raw = active.json().put("apps", JSONObject().put("state", "private name")
            .put("mode", "private name").put("issue", "private name")
            .put("vpn", "true").put("legacyConnected", 0).put("network", "private name"))
        val safe = Snapshot.read(raw)
        assertEquals(AppConnectivity(), safe.apps)
        assertFalse(safe.json().toString().contains("private name"))
    }

    @Test fun virtualNetworkIssuesSurviveFailedAndroidReadsAndRemainAdvisoryInHistory() {
        networks.denyCaps = true
        networks.denyLegacy = true
        val history = ConnectionLog(app)
        for (issue in VirtualIssue.entries) {
            val sample = AppConnectivity.read(cm, CompanionState.UNAVAILABLE, AppNetworkMode.SHIZUKU, issue)
            assertEquals(AppConnectivity(CompanionState.UNAVAILABLE, mode = AppNetworkMode.SHIZUKU, issue = issue), sample)
            history.record(false, true, LogEvent.APP_NETWORK, snapshot = active.copy(apps = sample))
        }
        val entries = ConnectionLog(app).entries().asReversed()
        assertEquals(VirtualIssue.entries, entries.map { it.snapshot?.apps?.issue })
        for (language in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(language))
            })
            val text = LogText(context)
            val title = context.getString(R.string.app_virtual_unavailable)
            val hint = context.getString(R.string.hint_app_virtual_failed)
            val export = text.export(entries)
            val reasons = mutableSetOf<String>()
            for (entry in entries) {
                val s = requireNotNull(entry.snapshot)
                assertEquals(AppNetworkMode.SHIZUKU, s.apps?.mode)
                assertEquals(title, text.title(entry))
                assertFalse(text.isIssue(entry))
                val reason = requireNotNull(text.reason(entry))
                assertTrue(reasons.add(reason))
                assertEquals(1, text.details(entry).lines().count { it == reason })
                val live = text.readings(s, false, live = true)
                val host = text.readings(s, true)
                val aware = text.readings(s.copy(transport = Transport.AWARE), false)
                for (line in listOf(title, reason, hint)) {
                    assertTrue(live.contains(line))
                    assertTrue(export.contains(line))
                    assertFalse(host.contains(line))
                    assertFalse(aware.contains(line))
                }
            }
        }
    }

    @Test fun disabledAndIdleModesDifferAndVirtualActivationDoesNotClaimValidation() {
        val text = LogText(app)
        fun status(mode: AppNetworkMode, state: CompanionState = CompanionState.OFF): String {
            val apps = AppConnectivity(state, vpn = true, validated = false, mode = mode)
            val snapshot = active.copy(transport = Transport.CLASSIC, apps = apps)
            assertEquals(snapshot, Snapshot.read(snapshot.json()))
            return text.readings(snapshot, false, live = true)
        }
        assertTrue(status(AppNetworkMode.OFF).contains(app.getString(R.string.app_network_disabled)))
        assertTrue(status(AppNetworkMode.AWARE).contains(app.getString(R.string.app_network_off)))
        assertTrue(status(AppNetworkMode.SHIZUKU).contains(app.getString(R.string.app_virtual_off)))
        val starting = status(AppNetworkMode.SHIZUKU, CompanionState.STARTING)
        assertTrue(starting.contains(app.getString(R.string.app_virtual_starting)))
        val ready = status(AppNetworkMode.SHIZUKU, CompanionState.ACTIVE)
        assertTrue(ready.contains(app.getString(R.string.app_virtual_active)))
        assertTrue(ready.contains(app.getString(R.string.hint_app_virtual_active)))
        assertFalse(ready.contains(app.getString(R.string.hint_app_network_active)))
        assertTrue(ready.contains(app.getString(R.string.diag_app_caps,
            app.getString(R.string.app_network_unknown), app.getString(R.string.app_network_no))))
    }

    @Test fun localizedControlLinkAndSuccessfulProbeExplainOfflineWithoutClaimingAnAppIsOnline() {
        val sample = AppConnectivity(CompanionState.ACTIVE, true, true, true, false)
        val connected = active.copy(apps = sample)
        val history = ConnectionLog(app)
        history.record(false, true, LogEvent.APP_NETWORK, snapshot = connected)
        history.record(false, true, LogEvent.PROBE_OK, snapshot = connected.copy(probe = ProbeResult.OK))
        val entries = ConnectionLog(app).entries()
        val probe = entries.first()
        val event = entries.last()
        assertEquals(connected, event.snapshot)
        assertTrue(event.event.advisory)
        assertFalse(event.event.issue || event.event.terminal)
        for (language in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(language))
            })
            val text = LogText(context)
            val export = text.export(entries)
            val live = text.readings(connected, false, live = true)
            val title = context.getString(R.string.app_network_active)
            val mismatch = context.getString(R.string.hint_app_network_offline)
            assertEquals(title, text.title(event))
            for (line in listOf(title, context.getString(R.string.hint_app_network_active),
                context.getString(R.string.diag_app_vpn, context.getString(R.string.app_network_yes)),
                context.getString(R.string.diag_app_legacy, context.getString(R.string.app_network_no)))) {
                assertTrue(live.contains(line))
                assertTrue(export.contains(line))
                assertFalse(text.readings(connected, true).contains(line))
            }
            assertFalse(text.readings(connected.copy(transport = Transport.AWARE), false).contains(title))
            assertTrue(export.contains(mismatch))
            assertTrue(requireNotNull(text.reason(probe)).contains(mismatch))
            assertFalse(text.details(probe.copy(host = true)).contains(mismatch))
            assertFalse(text.details(probe.copy(snapshot = connected.copy(probe = ProbeResult.DNS))).contains(mismatch))
            for (value in listOf(null, true)) {
                val other = connected.copy(apps = sample.copy(legacyConnected = value), probe = ProbeResult.OK)
                assertFalse(text.details(probe.copy(snapshot = other)).contains(mismatch))
            }
        }
    }
}
