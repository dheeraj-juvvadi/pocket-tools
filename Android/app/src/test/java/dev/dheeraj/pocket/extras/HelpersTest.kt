package dev.dheeraj.pocket.extras

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class HelpersTest {
    @Test fun rangesParse() {
        assertEquals(listOf(0, 1, 2, 6, 10, 11), PageRanges.parse("1-3, 7,11-", 12))
        assertEquals(listOf(0, 1), PageRanges.parse("-2", 12))
        assertEquals(listOf(4, 3, 2), PageRanges.parse("5–3", 12))
        assertEquals(listOf(0), PageRanges.parse("1,1,1", 12))
        assertEquals(emptyList<Int>(), PageRanges.parse(" ", 12))
        for (bad in listOf("0", "13", "a", "1-2-3", "-", "99999999999")) assertNull(bad, PageRanges.parse(bad, 12))
    }

    @Test fun rangesFormat() {
        assertEquals("1-3, 7, 11-12", PageRanges.format(listOf(11, 0, 2, 1, 6, 10)))
        assertEquals("", PageRanges.format(emptyList()))
    }

    @Test fun sizes() {
        assertEquals("999 B", Sizes.format(999))
        assertEquals("1 KB", Sizes.format(1_000))
        assertEquals("1.5 KB", Sizes.format(1_540))
        assertEquals("999 KB", Sizes.format(999_499))
        assertEquals("1 MB", Sizes.format(999_500))
        assertEquals("4.2 MB", Sizes.format(4_200_000))
        assertEquals("85% smaller", Sizes.change(1000, 150))
        assertEquals("99% smaller", Sizes.change(100_000, 1))
        assertNull(Sizes.change(1000, 1001))
    }

    @Test fun names() {
        assertEquals("invoice.final", FileNames.stem("invoice.final.pdf"))
        assertEquals("a_b", FileNames.stem("a/b.jpeg"))
        assertEquals("file", FileNames.stem(""))
        assertEquals(listOf("a.jpg", "A (2).jpg", "a (3).jpg"), FileNames.unique(listOf("a.jpg", "A.jpg", "a.jpg")))
    }

    /** A stand-in for an encoder: size grows with quality and area. */
    private fun encoder(full: Long, log: MutableList<Pair<Int, Double>>) = { quality: Int, scale: Double ->
        log += quality to scale
        SizeFit.Attempt(quality to scale, (full * (quality / 95.0).pow(2) * scale * scale).toLong())
    }

    @Test fun fitUsesHighestQualityThatFits() {
        val log = ArrayList<Pair<Int, Double>>()
        val (quality, scale) = SizeFit.find(500_000, true, encode = encoder(1_000_000, log))!!
        assertEquals(1.0, scale, 0.0)
        assertEquals(67, quality)
        assertTrue(log.size <= 8)
    }

    @Test fun fitShrinksWhenQualityIsNotEnough() {
        val (quality, scale) = SizeFit.find(20_000, true, encode = encoder(8_000_000, ArrayList()))!!
        assertTrue(quality >= 45 && scale < 0.5)
        val size = 8_000_000 * (quality / 95.0).pow(2) * scale * scale
        assertTrue("uses most of the allowance, got $size", size in 14_000.0..20_000.0)
    }

    @Test fun fitGivesUpInsteadOfLooping() {
        assertNull(SizeFit.find(1, true) { q, s -> SizeFit.Attempt(q to s, 1_000_000L) })
        val lossless = SizeFit.find(100, false) { q, s -> SizeFit.Attempt(q to s, (400 * s * s).toLong()) }!!
        assertEquals(100, lossless.first)
    }
}
