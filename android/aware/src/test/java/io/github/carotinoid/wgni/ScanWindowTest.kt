package io.github.carotinoid.wgni

import org.junit.Assert.assertEquals
import org.junit.Test

class ScanWindowTest {
    @Test fun repeatedCancellationDoesNotConsumeTheLastTwoScansWithHelpers() {
        val scans = ScanWindow()
        for (time in listOf(0L, 6_500L, 13_000L)) {
            assertEquals(0L, scans.delay(time, true))
            scans.started(time)
            assertEquals(0L, scans.delay(time, false))
        }
        assertEquals(11_000L, scans.delay(19_500, true))
        scans.started(19_500)
        scans.started(19_600)
        assertEquals(10_900L, scans.delay(19_600L, false))
        assertEquals(0L, scans.delay(30_500L, false))
        assertEquals(13_000L, scans.delay(30_500L, true))
        assertEquals(0L, scans.delay(43_500L, true))
    }

    @Test fun cooldownIsSharedAcrossSwitchesAndExpiresWhileIdle() {
        val scans = ScanWindow()
        scans.started(100)
        assertEquals(6_499L, scans.delay(101, true))
        assertEquals(0L, scans.delay(101, false))
        assertEquals(0L, scans.delay(50_000, true))
    }
}
