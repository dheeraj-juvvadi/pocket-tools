package dev.dheeraj.pocket.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTrackerTest {
    private val width = 640
    private val height = 480
    private val stride = width + 16

    private fun frame(pixel: (Int, Int) -> Int): ByteArray {
        val bytes = ByteArray((height - 1) * stride + width)
        for (y in 0 until height) for (x in 0 until width) {
            bytes[y * stride + x] = pixel(x / 2, y / 2).toByte()
        }
        return bytes
    }

    private fun page(shift: Int = 0) = frame { x, y ->
        val u = x - shift
        when {
            u < 32 + .06 * y || u >= 277 - .04 * y || y < 17 + .04 * u || y >= 212 - .02 * u -> 46
            u in 65..240 && y in 50..185 && y % 16 < 3 -> 32
            else -> 218
        }
    }

    private fun PageTracker.see(image: ByteArray, ms: Long) = read(image, width, height, stride, ms)

    @Test fun paddedPreviewWithTextAndPerspectiveFiresOnceAfterASteadyHold() {
        val image = page()
        val tracker = PageTracker(90, false)
        val result = (0..12).map { tracker.see(image, it * 150L) }
        assertEquals(PageHint.Hold, result.first().hint)
        assertNotNull(result.first().outline)
        assertFalse(result.take(6).any { it.capture })
        assertTrue(result[6].capture)
        assertEquals(1, result.count { it.capture })
    }

    @Test fun movementLostBordersAndLongFrameGapsRestartTheHold() {
        val tracker = PageTracker(0, false)
        val image = page()
        val shifted = page(18)
        repeat(12) { i -> assertFalse(tracker.see(if (i % 2 == 0) image else shifted, i * 180L).capture) }
        repeat(5) { assertFalse(tracker.see(image, 2160L + it * 160L).capture) }
        assertFalse(tracker.see(image, 3500L).capture)
        assertFalse(tracker.see(frame { _, _ -> 212 }, 3650L).capture)
        repeat(6) { assertFalse(tracker.see(image, 3800L + it * 150L).capture) }
        assertTrue(tracker.see(image, 4700L).capture)
    }

    @Test fun blankDarkClippedAndCheckerboardFramesDoNotTrigger() {
        val invalid = listOf(
            frame { _, _ -> 224 },
            frame { _, _ -> 22 },
            frame { x, y -> if (x < 260 && y in 20..208) 225 else 28 },
            frame { x, y -> if ((x / 24 + y / 24) % 2 == 0) 32 else 78 },
            frame { x, y -> if ((x / 28 + y / 28) % 2 == 0) 20 else 232 },
            frame { x, y -> if (x in 80..216 && y in 82..163) 224 else 50 },
            ByteArray(8)
        )
        for (bytes in invalid) {
            val tracker = PageTracker(90, false)
            repeat(10) { assertFalse(tracker.see(bytes, it * 180L).capture) }
        }
        assertNull(PageTracker(90, false).see(invalid.first(), 0).outline)
        assertEquals(PageHint.Light, PageTracker(90, false).see(invalid[1], 0).hint)
    }

    @Test fun overlayTracksDisplayTurnsAndFrontCameraMirroring() {
        val image = page()
        val upright = requireNotNull(PageTracker(0, false).see(image, 0).outline)
        val turned = requireNotNull(PageTracker(90, false).see(image, 0).outline)
        assertEquals(upright.clockwise(), turned)
        assertEquals(turned.clockwise(), PageTracker(180, false).see(image, 0).outline)
        val front = requireNotNull(PageTracker(90, true).see(image, 0).outline)
        assertTrue(front.isValid())
        assertEquals(1f - turned.points[1].x, front.points[0].x, .001f)
        assertEquals(turned.points[1].y, front.points[0].y, .001f)
    }
}
