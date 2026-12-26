package dev.dheeraj.pocket.video

import org.junit.Assert.assertEquals
import org.junit.Test

class StripSizeTest {
    @Test fun decodeEnoughForCellCropInBothOrientations() {
        assertEquals(306, stripDecodeEdge(1920, 1080, 84, 172))
        assertEquals(172, stripDecodeEdge(1080, 1920, 84, 172))
        assertEquals(240, stripDecodeEdge(1080, 1920, 135, 172))
        assertEquals(200, stripDecodeEdge(1200, 1200, 97, 200))
        assertEquals(160, stripDecodeEdge(160, 90, 120, 236))
        assertEquals(768, stripDecodeEdge(Int.MAX_VALUE, 1, 80, 166))
        assertEquals(1, stripDecodeEdge(0, 0, 0, 0))
    }
}
