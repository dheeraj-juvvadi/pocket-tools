package dev.dheeraj.pocket.video

import java.nio.ByteBuffer

/** Encoded samples in the order the file stores them. [track] is -1 when there are none left. */
internal interface SampleReader {
    val track: Int
    val timeUs: Long
    val keyframe: Boolean

    /** Bytes in the current sample, or -1 where the platform can't say. */
    val size: Long

    /** Throws [IllegalArgumentException] if [into] is too small, and stays on the same sample. */
    fun read(into: ByteBuffer): Int

    fun advance(): Boolean
}

internal fun interface SampleSink {
    fun write(track: Int, data: ByteBuffer, size: Int, timeUs: Long, keyframe: Boolean)
}

/**
 * What to copy. [startUs] is the time of a keyframe, or null for the first one. [endUs] comes from [cleanEnds],
 * or is null to copy to the end. Tracks are numbered as in the source.
 */
internal class CopyRange(val video: Int?, val audio: Int?, val startUs: Long? = null, val endUs: Long? = null)

internal class CopyTally {
    var video = 0
    var audio = 0
}

/** One buffer for the whole copy, which grows when a sample doesn't fit. */
internal class SampleBuffer(
    first: Int,
    private val limit: Int = LIMIT,
    private val allocate: (Int) -> ByteBuffer = ByteBuffer::allocateDirect,
) {
    var data: ByteBuffer = allocate(first.coerceIn(minOf(SMALLEST, limit), limit))
        private set

    fun load(reader: SampleReader): Int {
        if (reader.size > data.capacity()) grow(reader.size)
        while (true) {
            data.clear()
            try {
                return reader.read(data)
            } catch (e: IllegalArgumentException) {
                if (data.capacity() >= limit) throw e
                grow(data.capacity() * 2L)
            }
        }
    }

    private fun grow(bytes: Long) {
        if (bytes > limit && data.capacity() >= limit) throw IllegalArgumentException("Sample of $bytes bytes")
        data = allocate(bytes.coerceAtMost(limit.toLong()).toInt())
    }

    companion object {
        const val SMALLEST = 1024 * 1024
        const val LIMIT = 24 * 1024 * 1024
    }
}

/**
 * Copies [range] without decoding anything. Output times start at zero.
 *
 * The picture has to begin on a keyframe. Frames stored after that keyframe but shown before it lean on frames that
 * aren't being copied, so they are left out.
 */
internal fun copySamples(
    reader: SampleReader,
    range: CopyRange,
    buffer: SampleBuffer,
    sink: SampleSink,
    onTime: (Long) -> Unit = {},
): CopyTally {
    val tally = CopyTally()
    var origin = if (range.video == null) range.startUs else null
    var video = range.video != null
    var audio = range.audio != null
    var lastAudio = -1L

    fun send(track: Int, at: Long): Int {
        val keyframe = reader.keyframe
        val size = buffer.load(reader)
        if (size <= 0) return 0
        sink.write(track, buffer.data, size, at, keyframe)
        return 1
    }

    while ((video || audio) && reader.track >= 0) {
        val time = reader.timeUs
        val ended = range.endUs != null && time >= range.endUs
        when (reader.track) {
            range.video -> when {
                !video -> Unit
                ended -> video = false
                else -> {
                    if (origin == null && reader.keyframe && time >= (range.startUs ?: Long.MIN_VALUE)) origin = time
                    val from = origin
                    if (from != null && time >= from) {
                        tally.video += send(reader.track, time - from)
                        onTime(time)
                    }
                }
            }
            range.audio -> when {
                !audio -> Unit
                ended -> audio = false
                else -> {
                    if (range.video == null && origin == null) origin = time
                    val at = origin?.let { time - it } ?: -1
                    // The writer rejects sound that doesn't move forward.
                    if (at > lastAudio) {
                        tally.audio += send(reader.track, at)
                        lastAudio = at
                        if (range.video == null) onTime(time)
                    }
                }
            }
        }
        if (!reader.advance()) break
    }
    return tally
}

/**
 * Where a copy can stop without leaving a gap. Each result is the time of the first frame that is left out.
 *
 * Frames are [stored] in decoding order, so a frame shown later can be stored earlier. A stop is clean when every
 * frame stored before it is also shown before every frame stored after it.
 */
internal fun cleanEnds(stored: LongArray): LongArray {
    if (stored.size < 2) return LongArray(0)
    val earliestFrom = stored.copyOf()
    for (i in stored.size - 2 downTo 0) earliestFrom[i] = minOf(stored[i], earliestFrom[i + 1])
    val ends = LongArray(stored.size - 1)
    var count = 0
    var latest = Long.MIN_VALUE
    for (i in 1 until stored.size) {
        latest = maxOf(latest, stored[i - 1])
        if (latest < earliestFrom[i]) ends[count++] = earliestFrom[i]
    }
    return ends.copyOf(count)
}
