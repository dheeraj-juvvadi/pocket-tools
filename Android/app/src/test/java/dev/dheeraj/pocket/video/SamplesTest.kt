package dev.dheeraj.pocket.video

import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SamplesTest {
    private fun frame(time: Long, keyframe: Boolean = false, size: Int = 8) =
        Sample(PICTURE, time, keyframe, ByteArray(size) { time.toByte() })

    private fun copy(samples: List<Sample>, range: CopyRange, buffer: SampleBuffer = SampleBuffer(1024, allocate = ByteBuffer::allocate)): Recorder {
        val out = Recorder()
        copySamples(FakeReader(samples), range, buffer, out)
        return out
    }

    @Test
    fun aClipStartsAtZeroAndKeepsTheBytes() {
        val picture = (0 until 10).map { frame(it * 100L, it % 5 == 0) }
        val sound = (0 until 20).map { Sample(SOUND, it * 50L + 10, true, byteArrayOf(it.toByte())) }

        val out = copy(mixed(picture, sound), CopyRange(PICTURE, SOUND, startUs = 500, endUs = 800))

        assertEquals(listOf(0L, 100L, 200L), out.picture.map { it.timeUs })
        assertTrue(out.picture.first().keyframe)
        assertEquals(picture.subList(5, 8).map { it.bytes.toList() }, out.picture.map { it.bytes })
        assertEquals(listOf(10L, 60L, 110L, 160L, 210L, 260L), out.sound.map { it.timeUs })
        assertEquals(listOf(10, 11, 12, 13, 14, 15), out.sound.map { it.bytes.single().toInt() })
    }

    @Test
    fun framesThatLeanOnMissingOnesAreLeftOut() {
        // The two frames after the second keyframe are shown before it.
        val stored = listOf(frame(0, true), frame(300), frame(100), frame(200), frame(600, true), frame(400), frame(500), frame(700))

        val out = copy(stored, CopyRange(PICTURE, null, startUs = 600))

        assertEquals(listOf(0L, 100L), out.picture.map { it.timeUs })
    }

    @Test
    fun aMissedSeekWaitsForTheKeyframe() {
        val stored = (0 until 9).map { frame(it * 100L, it % 3 == 0) }
        assertEquals(6, copy(stored, CopyRange(PICTURE, null, startUs = 300)).picture.size)
    }

    @Test
    fun theFirstKeyframeIsUsedWhenNoStartIsGiven() {
        val stored = listOf(frame(90), frame(120, true), frame(150))
        assertEquals(listOf(0L, 30L), copy(stored, CopyRange(PICTURE, null)).picture.map { it.timeUs })
    }

    @Test
    fun soundOnItsOwnIsCopiedWhole() {
        // Encoders put a little silence before zero.
        val samples = listOf(-21L, 0L, 21L, 42L).map { Sample(SOUND, it, true, byteArrayOf(1)) }
        assertEquals(listOf(0L, 21L, 42L, 63L), copy(samples, CopyRange(null, SOUND)).sound.map { it.timeUs })
    }

    @Test
    fun soundThatStandsStillIsSkipped() {
        val samples = listOf(0L, 20L, 20L, 10L, 40L).map { Sample(SOUND, it, true, byteArrayOf(1)) }
        assertEquals(listOf(0L, 20L, 40L), copy(samples, CopyRange(null, SOUND)).sound.map { it.timeUs })
    }

    @Test
    fun soundBeforeThePictureIsLeftOut() {
        val samples = listOf(
            Sample(SOUND, 0, true, byteArrayOf(1)), frame(5, true), Sample(SOUND, 20, true, byteArrayOf(2)), frame(38),
        )
        val out = copy(samples, CopyRange(PICTURE, SOUND))
        assertEquals(listOf(15L), out.sound.map { it.timeUs })
        assertEquals(listOf(0L, 33L), out.picture.map { it.timeUs })
    }

    @Test
    fun nothingIsReadFarPastTheEnd() {
        val stored = (0 until 5000).map { frame(it * 100L, it % 50 == 0) }
        val reader = FakeReader(stored)
        copySamples(reader, CopyRange(PICTURE, null, startUs = 0, endUs = 1000), SampleBuffer(1024, allocate = ByteBuffer::allocate), Recorder())
        assertTrue(reader.timeUs <= 1100)
    }

    @Test
    fun aRangeWithNoKeyframeEndsToo() {
        val stored = (1 until 5000).map { frame(it * 100L) }
        val reader = FakeReader(stored)
        val tally = copySamples(reader, CopyRange(PICTURE, null, startUs = 0, endUs = 1000), SampleBuffer(1024, allocate = ByteBuffer::allocate), Recorder())
        assertEquals(0, tally.video)
        assertTrue(reader.timeUs <= 1100)
    }

    @Test
    fun theBufferGrowsForLargeKeyframes() {
        val stored = listOf(frame(0, true, size = 900), frame(100, size = 50))
        for (knowsSize in listOf(true, false)) {
            val sizes = mutableListOf<Int>()
            val buffer = SampleBuffer(100, limit = 1000) { sizes += it; ByteBuffer.allocate(it) }
            val out = Recorder()
            copySamples(FakeReader(stored, knowsSize), CopyRange(PICTURE, null), buffer, out)
            assertEquals(listOf(900, 50), out.picture.map { it.bytes.size })
            assertTrue("$sizes", sizes.all { it <= 1000 })
        }
    }

    @Test
    fun aSampleOverTheLimitIsAnErrorRatherThanMoreMemory() {
        val stored = listOf(frame(0, true, size = 5000))
        for (knowsSize in listOf(true, false)) {
            val sizes = mutableListOf<Int>()
            val buffer = SampleBuffer(100, limit = 1000) { sizes += it; ByteBuffer.allocate(it) }
            assertThrows(IllegalArgumentException::class.java) {
                copySamples(FakeReader(stored, knowsSize), CopyRange(PICTURE, null), buffer, Recorder())
            }
            assertTrue("$sizes", sizes.all { it <= 1000 })
        }
    }

    @Test
    fun aCutAfterEveryFrameIsCleanWithoutReordering() {
        assertArrayEquals(longArrayOf(1, 2, 3), cleanEnds(longArrayOf(0, 1, 2, 3)))
        assertArrayEquals(longArrayOf(), cleanEnds(longArrayOf(0)))
        assertArrayEquals(longArrayOf(), cleanEnds(longArrayOf()))
    }

    @Test
    fun cutsAvoidFramesStoredOutOfOrder() {
        // Shown 0 to 9, stored so that every third one comes first.
        assertArrayEquals(longArrayOf(1, 4, 7), cleanEnds(longArrayOf(0, 3, 1, 2, 6, 4, 5, 9, 7, 8)))
    }

    @Test
    fun aClipHoldsEveryFrameInItsRangeAndNoOthers() {
        repeat(300) { seed ->
            val random = Random(seed)
            val stored = pictures(random, groups = random.nextInt(2, 6), frames = random.nextInt(4, 40), held = random.nextInt(0, 5), open = random.nextBoolean())
            val all = stored.map { it.timeUs }.sorted()
            assertEquals("Test data shows each frame once", all.distinct(), all)
            val start = stored.filter { it.keyframe }.random(random).timeUs
            val ends = cleanEnds(stored.map { it.timeUs }.toLongArray()).filter { it > start }
            val end = ends.randomOrNull(random)
            val samples = mixed(stored, sound(all.last()))

            val out = copy(samples, CopyRange(PICTURE, SOUND, start, end), SampleBuffer(4096, allocate = ByteBuffer::allocate))

            val wanted = all.filter { it >= start && (end == null || it < end) }.map { it - start }
            assertEquals("seed $seed", wanted, out.picture.map { it.timeUs }.sorted())
            assertTrue("seed $seed", out.picture.first().keyframe && out.picture.first().timeUs == 0L)
            assertTrue("seed $seed", out.samples.all { it.timeUs >= 0 })
            assertEquals("seed $seed", samples.count { it.track == SOUND && it.timeUs >= start && (end == null || it.timeUs < end) }, out.sound.size)
        }
    }
}
