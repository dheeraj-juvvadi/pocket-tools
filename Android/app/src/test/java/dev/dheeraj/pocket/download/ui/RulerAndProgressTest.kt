package dev.dheeraj.pocket.download.ui

import dev.dheeraj.pocket.download.engine.TransferProgress
import dev.dheeraj.pocket.download.engine.TransferProgress.Stage
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RulerAndProgressTest {
    @Test fun everyGraduationMapsBackToTheCorrectStopAtDifferentWidthsAndDirections() {
        for (count in 2..16) for (width in listOf(320f, 390f, 620f, 1440f)) {
            val last = count - 1
            for (i in 0..last) {
                val radians = (i * 2f / last - 1f) * .245f
                val x = (205f + 724f * sin(radians)) * width / 410f
                assertEquals(i.toFloat(), rulerPosition(x, width, last, false), .0001f)
                assertEquals(i.toFloat(), rulerPosition(width - x, width, last, true), .0001f)
            }
            assertEquals(0f, rulerPosition(-width, width, last, false), 0f)
            assertEquals(last.toFloat(), rulerPosition(width * 2, width, last, false), 0f)
        }
    }

    @Test fun progressOnlyUsesMeasuredValues() {
        val partial = TransferProgress(Stage.DOWNLOADING, downloadedBytes = 4_253_263)
        assertEquals("4.3 MB", transferStatus(partial, true))
        assertFalse(transferStatus(partial, true).contains("%"))
        val exact = TransferProgress(Stage.DOWNLOADING, .5f, 22_000_000, 44_000_000, 2_000_000, 11)
        assertEquals("50% · 22 MB of 44 MB", transferStatus(exact, false))
        assertEquals("50% · 22 MB of 44 MB · 2 MB/s · 11 s left", transferStatus(exact, true))
        assertFalse(transferStatus(exact.copy(etaSeconds = 0), true).contains("left"))
        assertFalse(transferStatus(exact.copy(fraction = Float.NaN), true).contains("%"))
        assertEquals("Starting…", transferStatus(null, true))
        assertEquals("Finishing…", transferStatus(exact.copy(stage = Stage.PROCESSING), true))
    }
}
