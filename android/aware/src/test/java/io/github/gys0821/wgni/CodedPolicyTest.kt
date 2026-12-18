package io.github.gys0821.wgni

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
