package dev.dheeraj.pocket.photo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPresetTest {
    @Test fun savesAndRestoresEveryGradeField() {
        val grade = Grade().set(Adjustment.Warmth, 35).set(Adjustment.Exposure, 65)
            .withLook(Look.Coast).set(Adjustment.Amount, 44)
            .mix(Band.Blue, MixAxis.Hue, 54).mix(Band.Blue, MixAxis.Saturation, -40)
            .mix(Band.Red, MixAxis.Luminance, 2).point(1, 48).point(3, 166)
        val presets = listOf(PhotoPreset("Lagoon", grade), PhotoPreset("Silver", Grade(look = Look.Silver)))
        assertEquals(presets, readPresets(encodePresets(presets)))
    }

    @Test fun ignoresMissingOrInvalidPresetsAndBoundsValues() {
        assertTrue(readPresets(null).isEmpty())
        assertTrue(readPresets("[bad").isEmpty())
        val items = readPresets("""[{},{"name":"Saved","look":"Future","values":{"Exposure":700},"amount":-10}]""")
        assertEquals(1, items.size)
        assertEquals(Look.None, items.first().grade.look)
        assertEquals(300, items.first().grade[Adjustment.Exposure])
        assertEquals(0, items.first().grade.amount)
    }
}
