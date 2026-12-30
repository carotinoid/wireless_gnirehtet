package io.github.carotinoid.wgni

import org.junit.Assert.assertEquals
import org.junit.Test

class CodedQueueBudgetTest {
    @Test fun tracksTwoSecondsOfBulkWritesWithinBounds() {
        for (rate in listOf(1, 2, 4, 8, 16, 32)) {
            val budget = CodedQueueBudget()
            assertEquals(32 * 1024, budget.limit)
            repeat(2) { budget.wrote(rate * 1024, 1_000) }
            assertEquals((2 * rate).coerceIn(4, 32) * 1024, budget.limit)
        }
    }

    @Test fun ignoresShortPacketsAndOneOffPausesAndReopensGradually() {
        val budget = CodedQueueBudget()
        repeat(20) { budget.wrote(40, 2_000) }
        budget.wrote(1_500, 8_000)
        assertEquals(32 * 1024, budget.limit)
        budget.wrote(1_500, 1_000)
        assertEquals(4 * 1024, budget.limit)
        fun bufferedBurst() = repeat(32) { budget.wrote(1_024, 0) }
        bufferedBurst()
        assertEquals(4 * 1024, budget.limit)
        repeat(2) { budget.wrote(1_024, 500) }
        bufferedBurst()
        assertEquals(4 * 1024, budget.limit)
        bufferedBurst()
        assertEquals(8 * 1024, budget.limit)
        repeat(8) { bufferedBurst() }
        assertEquals(32 * 1024, budget.limit)
    }

    @Test fun preservesAndRecoversToNonPowerOfTwoMaxLimit() {
        val budget = CodedQueueBudget(maxBytes = 12 * 1024, minBytes = 4 * 1024)
        assertEquals(12 * 1024, budget.limit)
        repeat(2) { budget.wrote(1_500, 1_000) }
        assertEquals(4 * 1024, budget.limit)
        fun fastBurst() = repeat(12) { budget.wrote(1_024, 0) }
        fastBurst()
        fastBurst()
        assertEquals(8 * 1024, budget.limit)
        fastBurst()
        fastBurst()
        assertEquals(12 * 1024, budget.limit)
    }

    @Test fun customMinSampleBytesTracks512ByteCodedSegments() {
        val budget = CodedQueueBudget(maxBytes = 12 * 1024, minBytes = 4 * 1024, minSampleBytes = 530)
        repeat(2) { budget.wrote(530, 1_000) }
        assertEquals(4 * 1024, budget.limit)
        // Small ACKs below sampleFloor are still ignored.
        val steady = CodedQueueBudget(maxBytes = 12 * 1024, minBytes = 4 * 1024, minSampleBytes = 530)
        repeat(10) { steady.wrote(58, 2_000) }
        assertEquals(12 * 1024, steady.limit)
    }
}
