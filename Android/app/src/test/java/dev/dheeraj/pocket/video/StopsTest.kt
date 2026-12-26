package dev.dheeraj.pocket.video

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StopsTest {
    private class Finder(private val keyframes: LongArray) : KeyframeFinder {
        var lookups = 0
        override fun atOrBefore(timeUs: Long): Long? = keyframes.lastOrNull { it <= timeUs }.also { lookups++ }
        override fun after(timeUs: Long): Long? = keyframes.firstOrNull { it > timeUs }.also { lookups++ }
    }

    private fun stream(vararg stored: Pair<Long, Boolean>) = stored.map { (time, keyframe) -> Sample(PICTURE, time, keyframe, ByteArray(1)) }

    @Test
    fun lookupsInSortedTimes() {
        val times = longArrayOf(10, 20, 40)
        assertEquals(10L, times.nearestTo(0))
        assertEquals(20L, times.nearestTo(20))
        assertEquals("A tie goes to the earlier one", 20L, times.nearestTo(30))
        assertEquals(40L, times.nearestTo(31))
        assertEquals(40L, times.nearestTo(900))
        assertNull(longArrayOf().nearestTo(5))
        assertEquals(20L, times.lastBefore(40))
        assertEquals(40L, times.lastBefore(41))
        assertNull(times.lastBefore(10))
        assertEquals(40L, times.firstAfter(20))
        assertEquals(10L, times.firstAfter(9))
        assertNull(times.firstAfter(40))
        assertArrayEquals(longArrayOf(20, 40), times.within(11, 40))
    }

    @Test
    fun aWindowRunsBetweenKeyframesInTheOrderFramesAreShown() {
        val stored = stream(0L to true, 300L to false, 100L to false, 200L to false, 400L to true, 500L to false, 800L to true, 900L to false)

        val window = scanFrames(FakeReader(stored), untilUs = 350, lengthUs = 1000)!!

        assertEquals(0L, window.fromUs)
        assertEquals(400L, window.toUs)
        assertArrayEquals(longArrayOf(0, 100, 200, 300), window.frames)
        assertArrayEquals(longArrayOf(0), window.keyframes)
        assertArrayEquals(longArrayOf(100, 400), window.ends)
        assertFalse(window.reachesEnd)
        assertTrue(400 in window)
    }

    @Test
    fun framesStoredAfterTheNextKeyframeStillCount() {
        val stored = stream(0L to true, 100L to false, 400L to true, 200L to false, 300L to false, 500L to false, 600L to false)

        val window = scanFrames(FakeReader(stored), untilUs = 50, lengthUs = 700)!!

        assertArrayEquals(longArrayOf(0, 100, 200, 300), window.frames)
        // Stopping right before 400 would need the keyframe itself, so it isn't offered.
        assertArrayEquals(longArrayOf(100, 200), window.ends)
    }

    @Test
    fun theLastWindowEndsWithTheVideo() {
        val stored = stream(0L to true, 100L to false, 200L to true, 300L to false)

        val window = scanFrames(FakeReader(stored).seek(200), untilUs = 250, lengthUs = 400)!!

        assertTrue(window.reachesEnd)
        assertArrayEquals(longArrayOf(200, 300), window.frames)
        assertArrayEquals(longArrayOf(300, 400), window.ends)
    }

    @Test
    fun aVideoWithOneKeyframeIsReadInPart() {
        val stored = List(5000) { Sample(PICTURE, it * 100L, it == 0, ByteArray(1)) }

        val window = scanFrames(FakeReader(stored), untilUs = 1_000_000, lengthUs = 500_000, limit = 400)!!

        assertFalse(window.reachesEnd)
        assertTrue(window.frames.size in 300..400)
        assertEquals(window.toUs, window.ends.last())
        assertTrue(window.frames.last() < window.toUs)
    }

    @Test
    fun windowsTogetherHoldEveryFrameOnce() {
        repeat(200) { seed ->
            val random = Random(seed)
            val stored = pictures(random, groups = random.nextInt(2, 8), frames = random.nextInt(3, 30), held = random.nextInt(0, 5), open = random.nextBoolean())
            val length = stored.maxOf { it.timeUs } + 33_333
            val seen = mutableListOf<Long>()
            val ends = sortedSetOf<Long>()
            var from = 0L
            while (true) {
                val window = scanFrames(FakeReader(stored).seek(from), from + random.nextLong(400_000), length)
                assertNotNull("seed $seed", window)
                seen += window!!.frames.toList()
                ends += window.ends.toList()
                if (window.reachesEnd) break
                from = window.toUs
            }
            assertEquals("seed $seed", stored.map { it.timeUs }.sorted(), seen)
            val whole = cleanEnds(stored.map { it.timeUs }.toLongArray()).toList() + length
            assertTrue("seed $seed: every stop on offer is clean", whole.containsAll(ends))
        }
    }

    @Test
    fun theNearestKeyframeIsFoundWithFewLookups() {
        val finder = Finder(longArrayOf(0, 1_000_000, 2_000_000, 5_000_000))
        val map = KeyframeMap(finder)

        assertEquals(1_000_000L, map.nearest(1_400_000))
        assertEquals(2_000_000L, map.nearest(1_600_000))
        val before = finder.lookups
        assertEquals(1_000_000L, map.nearest(1_200_000))
        assertEquals("Nothing new to look up", before, finder.lookups)
        assertEquals(5_000_000L, map.nearest(90_000_000))
    }

    @Test
    fun aVideoThatStartsLateStillHasAFirstKeyframe() {
        assertEquals(40_000L, KeyframeMap(Finder(longArrayOf(40_000, 1_000_000))).nearest(0))
        assertNull(KeyframeMap(Finder(longArrayOf())).nearest(0))
    }

    @Test
    fun aRunOfKeyframesHasNoGaps() {
        val keyframes = LongArray(50) { it * 1_000_000L }
        val map = KeyframeMap(Finder(keyframes))

        assertArrayEquals(keyframes.copyOfRange(17, 24), map.around(20_000_000, 3))
        assertArrayEquals(keyframes.copyOfRange(0, 4), map.around(0, 3))
        assertArrayEquals(keyframes.copyOfRange(46, 50), map.around(49_000_000, 3))
        assertEquals(19_000_000L, map.previous(20_000_000))
        assertNull(map.previous(0))
        assertNull(map.next(49_000_000))
    }

    @Test
    fun longVideosAreNotListedWhole() {
        val keyframes = LongArray(30) { it * 1_000_000L }
        assertArrayEquals(keyframes, KeyframeMap(Finder(keyframes)).all(30))
        assertNull(KeyframeMap(Finder(keyframes)).all(29))
    }
}
