package io.github.carotinoid.wgni

import android.bluetooth.le.ScanCallback

// Android can throttle repeated LE scan registrations across scans in the
// same app. Count both helper and data scans and reserve room for B's choice.
internal class ScanWindow {
    private companion object { const val WINDOW_MS = 30_500L }
    private val starts = ArrayDeque<Long>()
    private var blockedUntil = 0L

    fun delay(now: Long, helper: Boolean): Long {
        while (starts.isNotEmpty() && now - starts.first() >= WINDOW_MS) starts.removeFirst()
        val capacity = if (helper) 3 else 5
        val space = if (starts.size < capacity) 0L else starts[starts.size - capacity] + WINDOW_MS - now
        val spacing = if (helper && starts.isNotEmpty()) starts.last() + 6_500L - now else 0L
        return maxOf(space, spacing, blockedUntil - now)
    }

    // The system can remember registrations made before this service started.
    fun failed(now: Long, errorCode: Int) {
        if (errorCode == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) blockedUntil = now + WINDOW_MS
    }

    fun started(now: Long) {
        starts.addLast(now)
        if (starts.size > 5) starts.removeFirst()
    }
}
