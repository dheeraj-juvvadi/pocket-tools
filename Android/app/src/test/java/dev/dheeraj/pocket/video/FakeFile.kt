package dev.dheeraj.pocket.video

import java.nio.ByteBuffer
import kotlin.random.Random

internal const val PICTURE = 0
internal const val SOUND = 1

internal class Sample(val track: Int, val timeUs: Long, val keyframe: Boolean, val bytes: ByteArray)

/** Stands in for the platform's demuxer, with the same rules about small buffers and running out. */
internal class FakeReader(private val samples: List<Sample>, private val knowsSize: Boolean = true) : SampleReader {
    private var at = 0
    private val current get() = samples.getOrNull(at)
    override val track get() = current?.track ?: -1
    override val timeUs get() = current?.timeUs ?: -1
    override val keyframe get() = current?.keyframe ?: false
    override val size get() = if (knowsSize) current?.bytes?.size?.toLong() ?: -1 else -1

    override fun read(into: ByteBuffer): Int {
        val bytes = current?.bytes ?: return -1
        if (bytes.size > into.capacity()) throw IllegalArgumentException("Buffer too small")
        into.put(bytes)
        into.flip()
        return bytes.size
    }

    override fun advance(): Boolean {
        if (at < samples.size) at++
        return at < samples.size
    }

    fun seek(timeUs: Long): FakeReader {
        at = samples.indexOfFirst { it.track == PICTURE && it.timeUs == timeUs }
        return this
    }
}

internal class Written(val track: Int, val timeUs: Long, val keyframe: Boolean, val bytes: List<Byte>)

internal class Recorder : SampleSink {
    val samples = mutableListOf<Written>()
    val picture get() = samples.filter { it.track == PICTURE }
    val sound get() = samples.filter { it.track == SOUND }

    override fun write(track: Int, data: ByteBuffer, size: Int, timeUs: Long, keyframe: Boolean) {
        samples += Written(track, timeUs, keyframe, List(size) { data[it] })
    }
}

/**
 * Pictures in decoding order. Each group starts with a keyframe and holds [frames] frames, where up to [held] frames
 * are stored after the later one they lean on. With [open], frames shown just before a keyframe are stored after it.
 */
internal fun pictures(random: Random, groups: Int, frames: Int, held: Int, open: Boolean, frameUs: Long = 33_333): List<Sample> {
    val stored = mutableListOf<Sample>()
    fun add(index: Int, keyframe: Boolean) {
        stored += Sample(PICTURE, index * frameUs, keyframe, random.nextBytes(random.nextInt(20, 400)))
    }
    fun between(from: Int, to: Int) {
        if (to - from < 2) return
        // The middle one first, the way layered encoders store them.
        val middle = if (random.nextBoolean()) (from + to) / 2 else from + 1
        add(middle, false)
        between(from, middle)
        between(middle, to)
    }
    var shown = 0
    add(0, true)
    val total = groups * frames
    while (shown < total - 1) {
        val nextKeyframe = (shown / frames + 1) * frames
        var next = shown + 1 + random.nextInt(held + 1)
        if (next >= nextKeyframe) next = if (open || nextKeyframe - shown == 1) nextKeyframe else nextKeyframe - 1
        if (next >= total) next = total - 1
        add(next, next % frames == 0)
        between(shown, next)
        shown = next
    }
    return stored
}

internal fun sound(lengthUs: Long, fromUs: Long = 0): List<Sample> =
    generateSequence(fromUs) { it + 21_333 }.takeWhile { it < lengthUs }
        .map { Sample(SOUND, it, true, byteArrayOf((it / 21_333).toByte(), 7)) }.toList()

/** Mixes the tracks the way the platform hands them out, always the one that is furthest behind. */
internal fun mixed(picture: List<Sample>, sound: List<Sample>): List<Sample> {
    val result = mutableListOf<Sample>()
    var p = 0
    var s = 0
    while (p < picture.size || s < sound.size) {
        val takePicture = s == sound.size || p < picture.size && picture[p].timeUs <= sound[s].timeUs
        result += if (takePicture) picture[p++] else sound[s++]
    }
    return result
}
