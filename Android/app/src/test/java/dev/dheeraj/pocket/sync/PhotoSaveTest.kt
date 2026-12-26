package dev.dheeraj.pocket.sync

import dev.dheeraj.pocket.fit.MAX_KB
import dev.dheeraj.pocket.photo.Dimensions
import org.junit.Assert.*
import org.junit.Test

class PhotoSaveTest {
    @Test fun sourceIsNeverAReencodedJpegEvenAtMaximumQuality() {
        val original = PhotoSavePlan()
        assertFalse(original.edited)
        assertEquals("Save original", original.action)
        val maximum = original.withQuality(100)
        assertEquals("Save copy", maximum.action)
        assertEquals(100, maximum.export().quality)
        assertEquals(original, maximum.withQuality(101))
        assertEquals(original, original.withEdge(873, 873))
        assertTrue(original.withEdge(872, 873).edited)
        assertTrue(original.copy(limitKB = 50).edited)
    }

    @Test fun limitsAndPixelControlsFollowTheIndividualPhoto() {
        val small = PhotoSaveRange(Dimensions(321, 481), 14_321L)
        val large = PhotoSaveRange(Dimensions(4032, 3024), 4_123_789L)
        assertEquals(481, small.maximum.longest)
        assertTrue(large.maximum.longest > small.maximum.longest)
        assertEquals(14, small.limits.last())
        assertEquals(4_123, large.limits.last())
        assertTrue(100 in large.limits)
        assertEquals(large.limits.sorted().distinct(), large.limits)
        assertEquals(listOf(1), PhotoSaveRange(Dimensions(1, 1), 105L).limits)
        assertEquals(MAX_KB, PhotoSaveRange(Dimensions(300, 200), Long.MAX_VALUE).limits.last())
    }

    @Test fun fittedAndManualSettingsCannotSilentlyOverrideOneAnother() {
        val manual = PhotoSavePlan().withQuality(74).withEdge(800, 1600)
        val fitted = manual.copy(limitKB = 110)
        assertEquals(manual, fitted.copy(limitKB = null))
        assertNull(fitted.withEdge(900, 1600).limitKB)
        assertNull(fitted.withQuality(93).limitKB)
        assertEquals(Dimensions(600, 800), manual.export().size(Dimensions(1200, 1600)))
        assertEquals("Save original", manual.withQuality(101).withEdge(1600, 1600).action)
    }
}
