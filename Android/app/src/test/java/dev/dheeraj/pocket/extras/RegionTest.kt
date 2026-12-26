package dev.dheeraj.pocket.extras

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class RegionTest {
    @Test fun pixelBoundsCoverEveryPartialPixelAtAnEdge() {
        val box = Region.enclosing(.901f, .22f, .097f, .01f)
        assertArrayEquals(intArrayOf(9, 1, 91, 22), box.pixels(100, 100))
        assertEquals(Region(0f,0f,1f,1f), box.pad(.5f, 1f))
        assertEquals(2, box.corner(.097f, .219f, .01f, .01f))
        assertEquals(-1, box.corner(.5f, .15f, .01f, .01f))
    }

    @Test fun resizeAndDragStayInsideAnImageEvenWhenSwappingCorners() {
        val r = Random(81)
        var box = Region.centered(.5f, .4f, .25f, .26f)
        repeat(3000) {
            val moved = box.move(r.nextFloat() * 4 - 2, r.nextFloat() * 4 - 2)
            assertEquals(moved.width, box.width, .0001f)
            assertEquals(moved.height, box.height, .0001f)
            box = moved.resize(it % 4, r.nextFloat()*1.3f-.15f, r.nextFloat()*1.3f-.15f)
            assertTrue(box.l >= 0 && box.r <= 1 && box.t >= 0 && box.b <= 1)
        }
    }

    @Test fun recognisesContactAndAccountLinesWithoutHidingOrdinaryWords() {
        for (line in listOf("hi@example.com", "name @ bank", "OTP: 3210", "Your code 4142 3144 5555",
            "PAN ABCDE1234F", "Contact +91 95555 44332", "IFSC BANK0123456")) assertTrue(line, HideHints.sensitive(line))
        for (line in listOf("Meet us tomorrow", "Station 54", "Pin this photo", "January 2027", "Page 5 of 12"))
            assertFalse(line, HideHints.sensitive(line))
    }
}
