package dev.dheeraj.pocket.video

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeskTest {
    private val second = 1_000_000L

    /** A video made of [stored] frames, whose answers arrive when [answer] is called. */
    private class Bench(val stored: List<Sample>, tool: VideoTool = VideoTool.Trim, frameUs: Long = 100_000) {
        val lengthUs = stored.maxOf { it.timeUs } + frameUs
        val shown = mutableListOf<Long>()
        val asked = mutableListOf<Pair<Marker, Long>>()
        private val open = mutableMapOf<Boolean, Pair<Marker, Long>>()
        private val index = KeyframeMap(object : KeyframeFinder {
            private val all = stored.filter { it.keyframe }.map { it.timeUs }
            override fun atOrBefore(timeUs: Long) = all.lastOrNull { it <= timeUs }
            override fun after(timeUs: Long) = all.firstOrNull { it > timeUs }
        })
        val keyframes = stored.filter { it.keyframe }.map { it.timeUs }
        val ends = cleanEnds(stored.map { it.timeUs }.toLongArray()).toList() + lengthUs
        val film = Film("Clip.mp4", 8_000_000, lengthUs, keyframes.first(), frameUs, 1920, 1080, 0, FilmTrack(0, "video/avc", ""), null, Wrapper.Mp4, false)
        val desk = Desk(tool, film, ask = { marker, time ->
            asked += marker to time
            open[marker == Marker.Start] = marker to time
        }, show = shown::add)

        /** Reads what was asked for last, as the model does. */
        fun answer() {
            val waiting = open.values.toList()
            open.clear()
            for ((marker, time) in waiting) {
                if (marker == Marker.Start) {
                    val run = index.around(index.nearest(time)!!, 6)
                    desk.give(KeyframeRun(run, index.previous(run.first()) == null, index.next(run.last()) == null))
                } else {
                    val from = index.atOrBefore((time - 1_500_000).coerceAtLeast(0))!!
                    desk.give(scanFrames(FakeReader(stored).seek(from), time + 1_500_000, lengthUs)!!)
                }
            }
        }

        fun settle() {
            repeat(10) { if (open.isNotEmpty()) answer() }
            assertTrue("Nothing left to read", open.isEmpty())
        }
    }

    /** Ten frames a second and a keyframe every second. */
    private fun plain(seconds: Int) = List(seconds * 10) { Sample(PICTURE, it * 100_000L, it % 10 == 0, ByteArray(1)) }

    @Test
    fun anUntouchedVideoIsKeptWhole() {
        val desk = Bench(plain(12)).desk
        assertTrue(desk.untouched)
        assertNull(desk.cutUs)
        assertEquals(12 * second, desk.clipUs)
        assertFalse(desk.waiting)
    }

    @Test
    fun theStartFollowsKeyframesWhileTheFingerMovesFreely() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.select(Marker.Start)
        bench.settle()

        desk.grab(Marker.Start)
        desk.drag(3_400_000)
        assertEquals(3_400_000, desk.fingerUs)
        assertEquals(3 * second, desk.startUs)
        desk.drag(3_600_000)
        assertEquals(4 * second, desk.startUs)
        desk.letGo()

        assertEquals(4 * second, desk.startUs)
        assertEquals("The picture is the one the clip starts on", 4 * second, bench.shown.last())
        assertNull(desk.held)
        assertFalse(desk.waiting)
    }

    @Test
    fun aFarStartWaitsForItsKeyframe() {
        val bench = Bench(plain(300))
        val desk = bench.desk
        desk.select(Marker.Start)
        bench.settle()

        desk.grab(Marker.Start)
        desk.drag(200_300_000)
        assertTrue("Saving has to wait", desk.waiting)
        assertEquals("No start that can't be used is ever shown", 0, desk.startUs)
        bench.answer()

        assertFalse(desk.waiting)
        assertEquals(200 * second, desk.startUs)
    }

    @Test
    fun theEndRestsOnACleanCutAndShowsTheLastFrameThatIsKept() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.select(Marker.End)
        bench.settle()

        desk.grab(Marker.End)
        desk.drag(7_160_000)
        assertEquals("Moves at once, even before the file answers", 7_160_000, desk.endUs)
        bench.settle()

        assertEquals(7_200_000, desk.endUs)
        assertEquals(7_100_000, desk.headUs)
        assertEquals(7_100_000, bench.shown.last())
        assertEquals(7_200_000L, desk.cutUs)
    }

    @Test
    fun theFarRightMeansNothingIsCut() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.grab(Marker.End)
        desk.drag(6 * second)
        bench.settle()
        desk.drag(99 * second)
        assertNull(desk.cutUs)
        assertTrue(desk.untouched)
        assertFalse(desk.waiting)
    }

    @Test
    fun theEndsNeverCross() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.select(Marker.Start)
        bench.settle()
        desk.grab(Marker.End)
        desk.drag(5_300_000)
        bench.settle()
        desk.letGo()

        desk.grab(Marker.Start)
        desk.drag(11 * second)
        assertEquals("The last keyframe that leaves half a second", 4 * second, desk.startUs)
        assertEquals(4_800_000, desk.fingerUs)
        desk.letGo()
        desk.grab(Marker.End)
        desk.drag(0)
        bench.settle()
        assertEquals(4_500_000, desk.endUs)
    }

    @Test
    fun stepsGoFromStopToStop() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.select(Marker.Start)
        bench.settle()
        assertFalse(desk.step(on = false))
        assertTrue(desk.step(on = true))
        assertTrue(desk.step(on = true))
        assertEquals(2 * second, desk.startUs)

        desk.select(Marker.End)
        bench.settle()
        assertFalse(desk.step(on = true))
        assertTrue(desk.step(on = false))
        assertEquals(11_900_000, desk.endUs)
        assertTrue(desk.step(on = true))
        assertTrue("Back at the full length", desk.endUs == desk.lengthUs)
    }

    @Test
    fun steppingFarReadsAheadInTime() {
        val bench = Bench(plain(60), VideoTool.Frame)
        val desk = bench.desk
        desk.select(Marker.Head)
        bench.settle()
        repeat(400) {
            assertTrue("Step $it", desk.step(on = true))
            bench.answer()
        }
        assertEquals(40 * second, desk.headUs)
        assertTrue("A window is read once in a while, not on every step: ${bench.asked.size}", bench.asked.size < 60)
    }

    @Test
    fun theLastStopSurvivesALengthThatIsTooShort() {
        val stored = plain(3)
        val film = Film("Clip.mp4", null, 2_880_000, 0, 100_000, 1920, 1080, 0, FilmTrack(0, "video/avc", ""), null, Wrapper.Mp4, false)
        val desk = Desk(VideoTool.Trim, film, { _, _ -> }, { })
        desk.give(scanFrames(FakeReader(stored), 9 * second, film.lengthUs)!!)
        desk.select(Marker.End)
        assertTrue(desk.step(on = false))
        assertTrue(desk.step(on = true))
        assertNull(desk.cutUs)
    }

    @Test
    fun aFrameIsARealOne() {
        val bench = Bench(plain(12), VideoTool.Frame)
        val desk = bench.desk
        desk.select(Marker.Head)
        bench.settle()
        desk.grab(Marker.Head)
        desk.drag(6_270_000)
        bench.settle()
        desk.letGo()
        assertEquals(6_300_000, desk.headUs)
        assertEquals(6_300_000, bench.shown.last())
        assertTrue(desk.exact)
    }

    @Test
    fun lookingThroughAClipDoesNotMoveItsEnds() {
        val bench = Bench(plain(12))
        val desk = bench.desk
        desk.grab(Marker.Head)
        desk.drag(6_270_000)
        desk.letGo()
        assertEquals(6_270_000, desk.headUs)
        assertEquals(Marker.Start, desk.marker)
        assertTrue(desk.untouched)
        assertTrue("Nothing has to be read for that", bench.asked.none { it.first != Marker.Start })
    }

    @Test
    fun bothEndsComeBackAfterTheAppWasClosed() {
        val bench = Bench(plain(200))
        val desk = bench.desk
        desk.restore(startUs = 40 * second, endUs = 90_300_000, headUs = 41 * second)
        bench.settle()
        assertEquals(40 * second, desk.startUs)
        assertEquals(90_300_000, desk.endUs)
        assertFalse(desk.waiting)
    }

    @Test
    fun whateverTheFingersDoAClipCanBeCut() {
        repeat(150) { seed ->
            val random = Random(seed)
            val stored = pictures(random, groups = random.nextInt(2, 12), frames = random.nextInt(8, 60), held = random.nextInt(0, 5), open = random.nextBoolean())
            val bench = Bench(stored, frameUs = 33_333)
            val desk = bench.desk
            desk.select(Marker.Start)
            repeat(40) {
                when (random.nextInt(6)) {
                    0 -> desk.select(if (random.nextBoolean()) Marker.Start else Marker.End)
                    1 -> desk.step(random.nextBoolean())
                    2 -> bench.answer()
                    3 -> desk.letGo()
                    else -> {
                        desk.grab(if (random.nextBoolean()) Marker.Start else Marker.End)
                        repeat(random.nextInt(1, 5)) { desk.drag(random.nextLong(-second, bench.lengthUs + second)) }
                    }
                }
            }
            bench.settle()
            assertFalse("seed $seed still waits", desk.waiting)
            assertTrue("seed $seed starts on a keyframe", desk.startUs in bench.keyframes)
            assertTrue("seed $seed ends cleanly at ${desk.endUs}", desk.endUs in bench.ends)
            assertTrue("seed $seed has a clip", desk.endUs > desk.startUs)
        }
    }
}
