package dev.dheeraj.pocket.extras

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadBudgetTest {
    @Test fun verySmallLimitStillTriesTheLastValidSize() {
        val scales = mutableListOf<Double>()
        val result = SizeFit.find(100, false, smallestScale = .1) { _, scale ->
            scales.add(scale)
            SizeFit.Attempt(scale, if (scale == .1) 90 else 1_000_000)
        }
        assertEquals(listOf(1.0, .1), scales)
        assertEquals(.1, result)
    }

    @Test fun eachLimitIsStrictAndIndependent() {
        val budget = UploadBudget(50_000L, false, 2)
        assertThrows(IllegalArgumentException::class.java) { budget.record(50_000) }
        budget.record(49_999)
        assertEquals(50_000L, budget.nextLimit())
        assertFalse(budget.verified())
        budget.record(49_999)
        assertEquals(99_998L, budget.used)
        assertTrue(budget.verified())
    }

    @Test fun oneAllowanceRedistributesUnusedBytesWithoutRoundingUp() {
        val budget = UploadBudget(50_000L, true, 3)
        assertEquals(16_667L, budget.nextLimit())
        budget.record(999)
        assertEquals(24_501L, budget.nextLimit())
        budget.record(21_000)
        assertEquals(28_001L, budget.nextLimit())
        assertThrows(IllegalArgumentException::class.java) { budget.record(28_001) }
        budget.record(28_000)
        assertTrue(budget.verified())
        assertEquals(49_999L, budget.used)
        assertThrows(IllegalStateException::class.java) { budget.nextLimit() }
    }

    @Test fun roundingCostsAtMostOneByteAcrossOneHundredPhotos() {
        for (count in 1..100) {
            for (kb in listOf(100L, 121L, 999L, 3_500L, 10_000L)) {
                val budget = UploadBudget(kb * 1000, true, count)
                repeat(count) { budget.record(budget.nextLimit() - 1) }
                assertTrue(budget.verified())
                assertEquals(kb * 1000 - 1, budget.used)
            }
        }
    }
}
