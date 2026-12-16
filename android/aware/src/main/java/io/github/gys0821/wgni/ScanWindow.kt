package io.github.gys0821.wgni

// Android can throttle repeated LE scan registrations across scans in the
// same app. Count both helper and data scans and reserve room for B's choice.
internal class ScanWindow {
    private val starts = ArrayDeque<Long>()

    fun delay(now: Long, helper: Boolean): Long {
        while (starts.isNotEmpty() && now - starts.first() >= 30_500L) starts.removeFirst()
        val capacity = if (helper) 3 else 5
        val space = if (starts.size < capacity) 0L else starts[starts.size - capacity] + 30_500L - now
        val spacing = if (helper && starts.isNotEmpty()) starts.last() + 6_500L - now else 0L
        return maxOf(space, spacing, 0L)
    }

    fun started(now: Long) {
        starts.addLast(now)
        if (starts.size > 5) starts.removeFirst()
    }
}
