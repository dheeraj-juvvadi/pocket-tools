package dev.dheeraj.pocket.extras

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class StitchPlanTest {
    private fun page(shift: Int, height: Int, header: Int = 0, footer: Int = 0, jitter: Int = 0): Strip {
        val noise = Random(shift + 5)
        return Strip(height, IntArray(height * Strip.COLUMNS) { idx ->
            val y = idx / Strip.COLUMNS
            val row = when {
                y < header -> y - 500
                y >= height - footer -> 5000 + y
                else -> y + shift
            }
            val signal = Random(row * 193 + idx % Strip.COLUMNS).nextInt(8, 249)
            signal + noise.nextInt(-jitter, jitter + 1)
        })
    }

    @Test fun findsAnExactOverlapWithNoChrome() {
        assertEquals(Seam(0, 476, true), ScreenshotMatch.between(page(0, 1280), page(804, 1280)))
    }

    @Test fun joinsTwoPicturesBehindStickyControlsAndCompressionNoise() {
        val a = page(200, 2120, 136, 83)
        val b = page(1360, 2120, 136, 83, 4)
        assertEquals(Seam(83, 877, true), ScreenshotMatch.between(a,b))
    }

    @Test fun refusesToGuessOnFlatRepeatedOrUnrelatedContent() {
        val blank = Strip(800, IntArray(800 * Strip.COLUMNS) { 255 })
        val repeated = Strip(800, IntArray(800 * Strip.COLUMNS) { it % Strip.COLUMNS * 8 })
        for (pair in listOf(blank to blank, repeated to repeated, page(0, 800) to page(990, 800)))
            assertEquals(Seam(), ScreenshotMatch.between(pair.first, pair.second))
    }

    @Test fun manualTrimCannotEatTheNextJoin() {
        val plan = StitchPlan(700, listOf(900, 900, 900), listOf(Seam(50, 210), Seam(35, 163)))
        assertEquals(2242, plan.height)
        assertEquals(BandCrop(210, 865), plan.cuts[1])
        assertEquals(24, plan.adjust(1, true, 5000).cuts[1].height)
        assertEquals(24, plan.adjust(0, false, 5000).cuts[1].height)
        assertEquals(SizeOfCopy(700, 2242), plan.output(12_000_000))
        val target = plan.output(180_000)
        assertTrue(target.width * target.height <= 180_000 + target.width)
    }

    @Test fun longConversationsRespectTheBitmapBudget() {
        val plan = StitchPlan(1080, List(20) { 2400 }, List(19) { Seam() })
        val target = plan.output(16_000_000)
        assertTrue(target.height <= 30_000)
        assertTrue(target.width.toLong() * target.height <= 16_001_000)
    }
}
