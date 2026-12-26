package dev.dheeraj.pocket.photo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoRecipeTest {
    private val photo = Dimensions(4032, 3024)

    @Test fun adjustmentSnapsAndFormatsSignedUnits() {
        assertEquals("+0.35 EV", Adjustment.Exposure.format(Adjustment.Exposure.snapped(33.4f)))
        assertEquals("-2.5°", Adjustment.Angle.format(-25))
        assertEquals(300, Adjustment.Exposure.snapped(399f))
        assertEquals(0, Adjustment.Sharpness.snapped(-30f))
        assertEquals("80%", Adjustment.Amount.format(80))
    }

    @Test fun oneUndoPerGestureAndBranchDropsRedo() {
        val history = EditHistory(0, 3)
        repeat(100) { history.preview(it) }
        history.commit()
        history.undo()
        assertEquals(0, history.current)
        assertFalse(history.canUndo)
        history.redo()
        assertEquals(99, history.current)
        history.undo()
        history.commit(7)
        assertFalse(history.canRedo)
        (8..18).forEach { history.commit(it) }
        repeat(10) { history.undo() }
        assertEquals(15, history.current)
    }

    @Test fun noOpDoesNotLoseHistoryOrAlterDefaultGrade() {
        val grade = Grade().set(Adjustment.Contrast, 80).set(Adjustment.Contrast, 0)
            .mix(Band.Red, MixAxis.Hue, 15).mix(Band.Red, MixAxis.Hue, 0)
        assertEquals(Grade(), grade)
        val history = EditHistory(grade)
        history.commit(grade.withLook(Look.Coast))
        history.undo()
        history.preview(grade)
        history.commit()
        assertTrue(history.canRedo)
    }

    @Test fun dimensionsRespectCropRotationAndOutputCaps() {
        assertEquals(Dimensions(3024, 4032), Frame().turn().dimensions(photo))
        assertEquals(Dimensions(3024, 3024), Frame().cropTo(Aspect.Square, photo).dimensions(photo))
        assertEquals(Dimensions(2048, 1536), photo.limited(2048))
        assertEquals(photo, photo.limited(9000))
        assertEquals(Dimensions(2000, 1500), photo.limited(Int.MAX_VALUE, 3_000_000))
        assertEquals(Dimensions(1, 1000), Dimensions(1, 20_000).limited(1000))
    }

    @Test fun straightenAlwaysInscribesBothAxes() {
        for (size in listOf(photo, photo.turned(1), Dimensions(6000, 900))) {
            for (angle in -450..450 step 5) {
                val frame = Frame(angle = angle)
                val k = frame.safeFraction(size)
                val theta = Math.toRadians(abs(angle) / 10.0)
                assertTrue(k * (size.w * cos(theta) + size.h * sin(theta)) <= size.w + .01)
                assertTrue(k * (size.h * cos(theta) + size.w * sin(theta)) <= size.h + .01)
            }
        }
    }

    @Test fun rotateAndMirrorKeepTheSameSelection() {
        val original = Frame(cut = Cut(.25f, .375f, .75f, 1f), angle = 111, aspect = Aspect.Portrait)
        assertEquals(original, original.turn().turn().turn().turn())
        assertEquals(original, original.flip().flip())
        assertEquals(Aspect.Landscape, original.turn().aspect)
        assertEquals(original.turn().turn().turn(), original.flip().turn().flip())
    }

    @Test fun randomCroppingNeverLeavesTheImage() {
        val random = Random(888)
        for (aspect in Aspect.entries) {
            var cut = Frame().cropTo(aspect, photo).cut
            val ratio = cut.width / cut.height
            repeat(800) {
                val x = random.nextInt(-1, 2)
                val y = random.nextInt(-1, 2)
                cut = cut.drag(x, y, random.nextFloat() - .5f, random.nextFloat() - .5f, aspect != Aspect.Free)
                assertTrue("Invalid cut $cut", cut.left >= 0 && cut.top >= 0 && cut.right <= 1f && cut.bottom <= 1f)
                assertTrue(cut.width > 0 && cut.height > 0)
                if (aspect != Aspect.Free) assertEquals(ratio, cut.width / cut.height, .001f)
            }
        }
    }

    @Test fun autoIsAdaptiveAndKeepsColourChoices() {
        val before = Grade().set(Adjustment.Tint, 15).withLook(Look.Alpine)
        assertEquals(before, before.autoTone(IntArray(256)))
        val dark = before.autoTone(IntArray(256) { if (it == 50) 100 else 0 })
        val bright = before.autoTone(IntArray(256) { if (it == 235) 100 else 0 })
        assertTrue(dark[Adjustment.Exposure] > 0 && bright[Adjustment.Exposure] < 0)
        assertEquals(15, dark[Adjustment.Tint])
        assertEquals(Look.Alpine, bright.look)
    }

    private fun process(grade: Grade, row: IntArray): IntArray {
        val out = IntArray(row.size)
        PhotoPipeline(grade, row.size, 1).row(row, row, row, out, 0)
        return out
    }

    @Test fun identityAndZeroIntensityAreBitExact() {
        val random = Random(24)
        val row = IntArray(8192) { random.nextInt() }
        assertArrayEquals(row, process(Grade(), row))
        for (look in Look.entries) {
            assertArrayEquals(row, process(Grade(look = look, amount = 0), row))
        }
    }

    @Test fun allAdjustmentsProduceARealChangeAndRetainAlpha() {
        val random = Random(998)
        val row = IntArray(512) { random.nextInt() }
        for (control in lightControls + colourControls + detailControls) {
            val changed = process(Grade().set(control, control.last), row)
            assertFalse("No change in $control", row.contentEquals(changed))
            assertTrue(changed.indices.all { (row[it] ushr 24) == (changed[it] ushr 24) })
        }
        for (look in Look.entries.drop(1)) assertFalse(row.contentEquals(process(Grade(look = look), row)))
    }

    @Test fun exposureActsInLinearLightAndSaturationCanReachGrey() {
        val row = intArrayOf(0xff808080.toInt(), 0xff3080f0.toInt())
        val brighter = process(Grade().set(Adjustment.Exposure, 100), row)
        assertEquals(176f, (brighter[0] and 255).toFloat(), 1f)
        val grey = process(Grade().set(Adjustment.Saturation, -100), row)
        val v = grey[1] and 255
        assertEquals(v, grey[1] ushr 8 and 255)
        assertEquals(v, grey[1] ushr 16 and 255)
    }

    @Test fun mixerOnlyAffectsSourcesInItsHueBand() {
        val input = intArrayOf(0xffff0000.toInt(), 0xff00ff00.toInt(), 0xff0000ff.toInt(), 0xffcccccc.toInt())
        for (axis in MixAxis.entries) {
            val output = process(Grade().mix(Band.Red, axis, -85), input)
            assertNotEquals(input[0], output[0])
            for (x in 1..3) assertEquals(input[x], output[x])
        }
    }

    @Test fun curveHonoursAnchorsAndRespectsRange() {
        val anchors = listOf(12, 199, 110, 235, 254)
        val lut = curveLut(anchors)
        for (i in linearCurve.indices) assertEquals(anchors[i].toFloat(), lut[linearCurve[i]], .0001f)
        assertTrue(lut.all { it in 12f..254f })
    }

    @Test fun histogramIgnoresInvisiblePixels() {
        val histogram = Histogram()
        histogram.add(0x00ff4488)
        histogram.add(0xff010203.toInt())
        assertEquals(1, histogram.luma.sum())
        assertEquals(1, histogram.red[1])
        assertEquals(1, histogram.green[2])
        assertEquals(1, histogram.blue[3])
    }
}
