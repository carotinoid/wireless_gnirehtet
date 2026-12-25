package io.github.carotinoid.wgni

import android.bluetooth.BluetoothGatt
import org.junit.Assert.*
import org.junit.Test

class CodedPolicyTest {
    @Test fun onlyOneReconnectForTransientConnectionErrors() {
        for (status in listOf(null, 8, 62, 133, 147, BluetoothGatt.GATT_FAILURE)) {
            val policy = CodedPolicy()
            assertTrue(policy.retryConnection(status))
            assertFalse(policy.retryConnection(status))
            assertFalse(policy.retryConnection(133))
            assertTrue(CodedPolicy.transientConnection(status))
        }
    }

    @Test fun noRetryOnCleanDisconnectOrAuthenticationAndPermissionErrors() {
        for (status in listOf(0, 5, 15, 19, 22, 137)) {
            assertFalse(CodedPolicy().retryConnection(status))
            assertFalse(CodedPolicy.transientConnection(status))
        }
    }

    @Test fun onlyTemporaryScanFailuresCanRediscover() {
        for (code in listOf(2, 3, 5, 6)) assertTrue(CodedPolicy.transientScan(code))
        for (code in listOf(0, 1, 4, 99)) assertFalse(CodedPolicy.transientScan(code))
    }

    @Test fun retryPreferenceOnceFromFirstTransientUpdateDuringHealthyTraffic() {
        for (status in listOf(BluetoothGatt.GATT_CONNECTION_CONGESTED, BluetoothGatt.GATT_FAILURE)) {
            val policy = CodedPolicy()
            policy.watchPreference()
            policy.preferenceUpdate(100, status)
            policy.preferenceUpdate(4_000, status)
            assertFalse(policy.retryPreference(5_099, TrafficSample()))
            assertFalse(policy.retryPreference(5_100, TrafficSample(writeMs = 5_000)))
            assertFalse(policy.retryPreference(5_100, TrafficSample(peerAgeMs = 20_000)))
            assertTrue(policy.retryPreference(5_100, TrafficSample(writeMs = 4_999, peerAgeMs = 19_999)))
            assertFalse(policy.pollSignal(5_101, TrafficSample()))
            policy.preferenceUpdate(6_000, status)
            assertFalse(policy.retryPreference(11_000, TrafficSample()))
        }
    }

    @Test fun preferenceExpiresAfterThirtySecondsOrAnyDefinitiveUpdate() {
        val policy = CodedPolicy()
        fun failure(now: Long) = policy.preferenceUpdate(now, BluetoothGatt.GATT_FAILURE)
        failure(0)
        assertFalse(policy.retryPreference(5_000, TrafficSample()))
        for (status in listOf(BluetoothGatt.GATT_SUCCESS, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION)) {
            policy.watchPreference()
            failure(0)
            policy.preferenceUpdate(1_000, status)
            failure(2_000)
            assertFalse(policy.retryPreference(7_000, TrafficSample()))
        }
        policy.watchPreference()
        failure(0)
        failure(29_999)
        assertFalse(policy.retryPreference(30_000, TrafficSample()))
        failure(31_000)
        assertFalse(policy.retryPreference(36_000, TrafficSample()))
        policy.watchPreference()
        failure(0)
        assertTrue(policy.retryPreference(29_999, TrafficSample()))
    }

    @Test fun signalPollingYieldsToStallsAndIgnoresCallbackBursts() {
        val policy = CodedPolicy()
        assertTrue(policy.pollSignal(0, TrafficSample()))
        assertFalse(policy.pollSignal(3_999, TrafficSample()))
        assertFalse(policy.pollSignal(5_000, TrafficSample(writeMs = 5_000)))
        assertFalse(policy.pollSignal(10_000, TrafficSample(peerAgeMs = 20_000)))
        assertTrue(policy.pollSignal(10_001, TrafficSample(peerAgeMs = 5)))
    }

    @Test fun missingSignalBacksOffAndAValidReadingRestoresTheNormalCadence() {
        val policy = CodedPolicy()
        var now = 0L
        for (wait in listOf(4_000, 10_000, 20_000, 30_000, 30_000)) {
            assertTrue(policy.pollSignal(now, TrafficSample()))
            policy.signalRead(now, false)
            now += wait
            assertFalse(policy.pollSignal(now - 1, TrafficSample()))
        }
        assertTrue(policy.pollSignal(now, TrafficSample()))
        policy.signalRead(now, true)
        assertTrue(policy.pollSignal(now + 5_000, TrafficSample()))
    }
}
