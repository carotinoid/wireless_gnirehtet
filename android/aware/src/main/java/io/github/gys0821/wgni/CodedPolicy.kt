package io.github.gys0821.wgni

import android.bluetooth.BluetoothGatt

// Per B-side discovery. Neither signal strength nor traffic can switch a
// long-range connection to the faster coding or high connection priority.
internal class CodedPolicy {
    companion object {
        const val CODING = 8
        const val RETRY_MS = 800L
    }

    private var retried = false
    private var nextSignal = 0L
    private var misses = 0

    // Connection-state callbacks can contain HCI status codes (timeout and
    // failure to establish) or Android's generic GATT error. Keep the same
    // advertised peer for just one more attempt, without another scan.
    fun retryConnection(status: Int): Boolean {
        if (retried) return false
        when (status) {
            0x08, 0x3e, 133, BluetoothGatt.GATT_FAILURE -> retried = true
            else -> return false
        }
        return true
    }

    // RSSI is diagnostic only. Skip optional reads during a stall and limit
    // polls even if traffic or DNS callbacks arrive between scheduled checks.
    fun pollSignal(now: Long, traffic: TrafficSample): Boolean {
        if (now < nextSignal || traffic.writeMs >= 5_000 || (traffic.peerAgeMs ?: 0L) >= 20_000) return false
        nextSignal = now + 4_000
        return true
    }

    fun signalRead(now: Long, valid: Boolean) {
        misses = if (valid) 0 else minOf(4, misses + 1)
        if (misses >= 2) nextSignal = now + (misses - 1) * 10_000L
    }
}
