package dev.dheeraj.pocket.fit

import dev.dheeraj.pocket.photo.Dimensions
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FitPlanTest {
    private val original = Dimensions(2400, 1800)

    @Test fun limitRejectsEqualityAndRetainsTheSuccessfulBytes() {
        val spec = FitSpec(100)
        assertEquals(99_999, spec.maxBytes)
        assertEquals("99.99 KB", displayBytes(99_999))
        val result = FitSearch.find(spec, original) { _, quality ->
            val length = 20_000 + quality * 1_000
            Compression(length.toLong(), ByteArray(length) { quality.toByte() })
        }
        assertEquals(79, result.quality)
        assertEquals(99_000, result.data.size)
        assertTrue(result.data.all { it == result.quality.toByte() })
    }

    @Test fun smallerAreaKeepsSourceAspectAndStopsUnderTheCap() {
        val spec = FitSpec(50)
        val first = spec.startingSize(original, 8_000_000)
        val result = FitSearch.find(spec, first) { size, quality ->
            val length = 640L + size.pixels * quality / 360
            Compression(length, if (length <= spec.maxBytes) ByteArray(length.toInt()) else null)
        }
        assertTrue(result.data.size in 1..49_999)
        assertTrue(result.size.w < first.w)
        assertEquals(original.ratio, result.size.ratio, .005f)
        assertTrue(result.quality in 58..96)
    }

    @Test fun exactPixelsUseQualityOnly() {
        val fixed = Dimensions(413, 531)
        val spec = FitSpec(20, fixed)
        val result = FitSearch.find(spec, fixed) { size, quality ->
            assertEquals(fixed, size)
            val length = 4_000L + quality * 500
            Compression(length, if (length <= spec.maxBytes) ByteArray(length.toInt()) else null)
        }
        assertEquals(fixed, result.size)
        assertEquals(31, result.quality)
    }

    @Test(expected = FitLimit::class)
    fun impossibleFixedRequestNeverShrinks() {
        FitSearch.find(FitSpec(1, original), original) { size, _ ->
            assertEquals(original, size)
            Compression(1000, null)
        }
    }

    @Test fun largerBatchesKeepCustomLimitsOverTenMegabytes() {
        val batch = FitDraft(limit = "99999", maxKB = MAX_SET_KB)
        assertEquals(99999, batch.kb)
        assertEquals("99.999", batch.switchUnit(true).limit)
        assertEquals(100000, batch.copy(limit = "100", mb = true).kb)
        assertNull(batch.copy(limit = "100.001", mb = true).kb)
        assertNull(batch.spec())
    }

    @Test fun decimalMegabytesAndUnitChangesAreByteExact() {
        assertEquals(1_499_999, FitDraft(limit = "1.5", mb = true).spec()?.maxBytes)
        assertEquals(1_499_999, FitDraft(limit = "1,5", mb = true).spec()?.maxBytes)
        assertEquals(999, FitDraft(limit = "0.001", mb = true).spec()?.maxBytes)
        for (bad in listOf("", ".", "0", "10.001", "0.0001", "-1.5", "8 MB", "1e3")) {
            assertNull(FitDraft(limit = bad, mb = true).spec())
        }
        for (cap in listOf(1,50,100,125,999,1500,9901,10000)) {
            val old = FitDraft(limit = cap.toString())
            val mb = old.switchUnit(true)
            assertEquals(old.spec(), mb.spec())
            assertEquals(old, mb.switchUnit(false))
        }
    }

    @Test fun capAndExactInputsDoNotSilentlyChangeMeaning() {
        for (invalid in listOf("", "0", " 100", "10.5", "1,000", "100KB", "-30", "10001", "9999999999999")) {
            assertNull(FitDraft(limit = invalid).spec())
        }
        assertEquals(250, FitDraft(limit = "250").spec()?.kb)
        assertNull(FitDraft(exact = true, width = "320", height = "").spec())
        assertNull(FitDraft(exact = true, width = "4000", height = "4000").spec())
        assertNotNull(FitDraft(exact = true, width = "4000", height = "3000").spec())
        assertNotNull(FitDraft(exact = false, width = "bad", height = "bad").spec())
    }

    @Test fun cropAnchorsAndFitMarginsAreGeometricallyCorrect() {
        val target = Dimensions(600, 600)
        val crop = FitSpec(200, target, Framing.Crop)
        assertEquals(Placement(-100f, 0f, 800f, 600f), placement(original, target, crop))
        assertEquals(-200f, placement(original, target, crop.copy(x = 1f)).left, .001f)
        assertEquals(0f, placement(original, target, crop.copy(x = 0f)).left, .001f)
        assertEquals(Placement(0f, 75f, 600f, 450f), placement(original, target, crop.copy(framing = Framing.Fit)))
    }

    @Test fun overflowIsCountedButNeverReturned() {
        val trial = TrialBuffer(4)
        trial.write(byteArrayOf(1, 2, 3, 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), trial.finish().data)
        trial.write(5)
        trial.write(ByteArray(100_000))
        assertEquals(100_005L, trial.finish().count)
        assertNull(trial.finish().data)
    }

    @Test fun loweringSizeIsBoundedAndNeverUpscales() {
        assertEquals(original, FitSpec(500).startingSize(original, 12_000_000))
        val extreme = Dimensions(100_000, 20)
        val small = FitSpec(5).startingSize(extreme, 1_000_000)
        assertTrue(small.longest <= MAX_EDGE && small.h >= 1)
    }
}
