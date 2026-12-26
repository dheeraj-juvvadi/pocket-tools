package dev.dheeraj.pocket.video

import android.media.MediaExtractor
import java.io.Closeable

/**
 * Finds keyframes and frame times. It reads encoded samples and never decodes them, so it is quick, but each step does
 * touch the file. Use it from one thread at a time.
 */
internal class FrameIndex(source: VideoSource, private val film: Film) : KeyframeFinder, Closeable {
    private val file = source.open()
    private val extractor = MediaExtractor()
    private val unread = HashSet<Long>()
    val keyframes = KeyframeMap(this)

    init {
        try {
            extractor.setDataSource(file)
            extractor.selectTrack(film.picture.index)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun atOrBefore(timeUs: Long): Long? {
        extractor.seekTo((timeUs + SLACK).coerceAtLeast(0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        return current()
    }

    override fun after(timeUs: Long): Long? {
        val from = (timeUs + SLACK).coerceAtLeast(0)
        extractor.seekTo(from, MediaExtractor.SEEK_TO_NEXT_SYNC)
        current()?.let { if (it > timeUs) return it }
        // Either there is none, or this file type only seeks backwards. Walking on settles it.
        extractor.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        repeat(WALK) {
            if (!extractor.advance()) return null
            if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0 && extractor.sampleTime > from) return extractor.sampleTime
        }
        return null
    }

    private fun current(): Long? = if (extractor.sampleTrackIndex < 0) null else extractor.sampleTime

    fun runAround(timeUs: Long): KeyframeRun? {
        val run = keyframes.around(keyframes.nearest(timeUs) ?: return null, 12)
        return KeyframeRun(run, keyframes.previous(run.first()) == null, keyframes.next(run.last()) == null)
    }

    /** Every keyframe, or null when there are more than [limit]. */
    fun wholeRun(limit: Int, onEach: () -> Unit): KeyframeRun? {
        val first = keyframes.atOrBefore(0) ?: return null
        // The first gap usually gives a long video away without listing it.
        val gap = (keyframes.next(first) ?: film.lengthUs) - first
        if (gap > 0 && (film.lengthUs - first) / gap > limit * 2) return null
        return keyframes.all(limit, onEach)?.let { KeyframeRun(it, first = true, last = true) }
    }

    /** The frames around [timeUs]. Null when keyframes are so far apart that reading up to it would take too long. */
    fun windowAround(timeUs: Long, onSample: () -> Unit): FrameWindow? {
        val from = keyframes.atOrBefore((timeUs - REACH).coerceAtLeast(0)) ?: return null
        if (from in unread) return null
        extractor.seekTo(from + SLACK, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val window = scanFrames(ExtractorReader(extractor), timeUs + REACH, film.lengthUs, onSample = onSample)
        if (window != null && timeUs in window) return window
        unread += from
        return null
    }

    override fun close() {
        extractor.release()
        file.close()
    }

    private companion object {
        /** Times are rounded to microseconds more than once on the way, so an exact match can miss by one. */
        const val SLACK = 500L
        const val WALK = 3000
        const val REACH = 1_500_000L
    }
}
