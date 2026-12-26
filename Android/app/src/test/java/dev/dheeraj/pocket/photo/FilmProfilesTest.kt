package dev.dheeraj.pocket.photo

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class FilmProfilesTest {
    private fun render(grade: Grade, pixels: IntArray, y: Int = 127, height: Int = 255): IntArray {
        val pipeline = PhotoPipeline(grade, pixels.size, height)
        return IntArray(pixels.size).also { pipeline.row(pixels, pixels, pixels, it, y) }
    }

    private fun rgb(r: Int, g: Int, b: Int) = -0x1000000 or (r shl 16) or (g shl 8) or b
    private fun channelRange(pixel: Int): Int {
        val r = pixel ushr 16 and 255
        val g = pixel ushr 8 and 255
        val b = pixel and 255
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    @Test fun monochromeNeverLeaksChromaEvenOnColouredFabrics() {
        val input = IntArray(1024) { rgb(it * 31 % 256, it * 37 % 256, it * 7 % 256) }
        val output = render(Grade(look = Look.DBlack), input)
        assertTrue(output.all { channelRange(it) == 0 })
    }

    @Test fun brightGreysStayBrightAndDoNotPickUpAGreenDeficit() {
        for (camera in listOf(Look.FXN, Look.FXN2, Look.Negative135)) {
            for (x in 50..243 step 4) {
                val input = IntArray(31) { rgb(x, x, x) }
                val y = render(Grade(look = camera, filmGrain = false), input)[15]
                val g = y ushr 8 and 255
                val rb = ((y ushr 16 and 255) + (y and 255)) / 2
                assertTrue(camera.label + " shift at " + x, abs(rb - g) <= 1)
                if (x >= 190) assertTrue(g >= x - 6)
            }
        }
    }

    @Test fun allCameraCurvesAreMonotoneAtTheCentreWithGrainOff() {
        val cameras = Look.entries.filter { it.film != null }
        assertTrue(cameras.size >= 10)
        for (camera in cameras) {
            val grade = Grade(look = camera, filmGrain = false)
            var last = -1
            for (i in 0..255) {
                val value = luminance(render(grade, intArrayOf(rgb(i, i, i)))[0])
                assertTrue(camera.label + " rolled back at " + i, value >= last)
                last = value
            }
        }
    }

    @Test fun frameAndTextureChoicesPersistWithoutModifyingManualGrain() {
        val grade = Grade(look = Look.Negative135, filmGrain = false, border = FilmBorder.Strip)
            .set(Adjustment.Grain, 12)
        assertEquals(.12f, grade.effective(Adjustment.Grain), .0001f)
        assertEquals(FilmBorder.Off, grade.withLook(Look.None).border)
        val data = listOf(PhotoPreset("Film record", grade))
        assertEquals(data, readPresets(encodePresets(data)))
    }

    @Test fun zeroStrengthIsTransparentOverManualEdits() {
        val input = IntArray(768) { rgb((it * 3) % 256, it * 7 % 255, it * 11 % 256) }
        val base = Grade().mix(Band.Red, MixAxis.Hue, 16).set(Adjustment.Highlights, -15)
            .point(2, 164).set(Adjustment.Warmth, 7).set(Adjustment.Grain, 8)
        val expected = render(base, input)
        for (look in Look.entries) {
            assertArrayEquals(look.label, expected, render(base.copy(look = look, amount = 0), input))
        }
    }
}
