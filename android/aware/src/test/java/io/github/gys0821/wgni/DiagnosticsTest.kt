package io.github.gys0821.wgni

import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticsTest {
    @Test fun routeDistinguishesVpnAndValidationFromPhysicalTransport() {
        assertEquals(Route.NONE, Route.from(null))
        val caps = ShadowNetworkCapabilities.newInstance()
        val info = shadowOf(caps)
        assertEquals(Route.OTHER, Route.from(caps))
        info.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertEquals(Route.WIFI, Route.from(caps))
        info.removeTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        info.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        info.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertEquals(Route.CELLULAR_UNVALIDATED, Route.from(caps))
        info.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertEquals(Route.CELLULAR, Route.from(caps))
        info.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertEquals(Route.OTHER, Route.from(caps))
        info.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(Route.VPN, Route.from(caps))
    }

    @Test fun snapshotRoundTripKeepsLargeCountersAndSeparatesZeroFromMissingValues() {
        val full = Snapshot(
            stage = Stage.ACTIVE, route = Route.CELLULAR_UNVALIDATED,
            interactive = false, saving = true, idle = true,
            elapsedMs = 32801, channels = listOf(2412, 5180),
            traffic = TrafficSample(5_000_000_000L, 7_000_000_000L, 4, 2, 0, 30001, 5, 2, 3, 2700),
            dns = DnsSample(2, 1, 3, 42, 5), replyTimeouts = 2,
            error = ErrorInfo.from(IOException("private", ErrnoException("secret", OsConstants.ECONNRESET))),
            probe = ProbeResult.TIMEOUT, probeMs = 6001, rate = TransferRate(100, 201)
        )
        assertEquals("IOException · ECONNRESET", full.error?.label())
        val empty = Snapshot(traffic = TrafficSample(), dns = DnsSample())
        for (snapshot in listOf(full, empty, Snapshot(), empty.copy(transport = Transport.CLASSIC),
            empty.copy(transport = Transport.CODED))) {
            val encoded = snapshot.json().toString()
            assertFalse(encoded.contains("private"))
            assertFalse(encoded.contains("secret"))
            assertEquals(snapshot, Snapshot.read(JSONObject(encoded)))
        }
        val legacy = full.json().apply { remove("transport") }
        assertEquals(full, Snapshot.read(legacy))
    }

    @Test fun failureClassificationRetainsOnlyKnownNames() {
        class PrivateName : IOException("192.0.2.137 private.example 98761234")
        assertNull(ErrorInfo.from(null))
        val privateFailure = requireNotNull(ErrorInfo.from(PrivateName()))
        assertEquals("IOException", privateFailure.label())
        val json = privateFailure.json()
        assertEquals(1, json.length())
        assertEquals("IOException", json.getString("type"))
        json.put("errno", "private.example")
        assertEquals(privateFailure, ErrorInfo.read(json))
        json.put("type", "private.example")
        assertThrows(NoSuchElementException::class.java) { ErrorInfo.read(json) }

        val refused = ConnectException().apply { initCause(ErrnoException("connect", OsConstants.ECONNREFUSED)) }
        assertEquals("ConnectException · ECONNREFUSED", ErrorInfo.from(refused)?.label())
        assertEquals("SocketTimeoutException", ErrorInfo.from(SocketTimeoutException())?.label())
        assertEquals("ErrnoException", ErrorInfo.from(ErrnoException("secret", Int.MAX_VALUE))?.label())
    }
}
