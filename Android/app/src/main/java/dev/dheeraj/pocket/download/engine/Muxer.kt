package dev.dheeraj.pocket.download.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import dev.dheeraj.pocket.storage.SpaceBudget
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal interface Muxer {
    /**
     * Copies the tracks into one new file in [folder] without re-encoding. [video] may carry its own sound,
     * in which case [audio] is null. Throws [EngineError.COMBINE_FAILED] when the phone can't write them.
     */
    suspend fun combine(video: File?, audio: File?, folder: File, onProgress: (Float) -> Unit): File
}

internal class PlatformMuxer(private val support: MuxSupport) : Muxer {
    private class Track(val source: File, val extractor: MediaExtractor, val format: MediaFormat, val codec: Codec) {
        val start = extractor.sampleTime.coerceAtLeast(0)
        var shift = 0L
        var output = -1
        val isDone get() = extractor.sampleTrackIndex < 0
        val time get() = (extractor.sampleTime - shift).coerceAtLeast(0)
    }

    override suspend fun combine(video: File?, audio: File?, folder: File, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val extractors = mutableListOf<MediaExtractor>()
            var muxer: MediaMuxer? = null
            var output: File? = null
            var finished = false
            try {
                val picture = video?.let { track(it, "video/", extractors) }
                val sound = (audio ?: video)?.let { track(it, "audio/", extractors) }
                val tracks = listOfNotNull(picture, sound)
                if (tracks.isEmpty() || video != null && picture == null) throw failure("No readable track")
                val container = support.container(picture?.codec, sound?.codec) ?: throw failure("Codecs don't share a container")
                align(tracks)
                if (Build.VERSION.SDK_INT == 26 && container == Container.MP4 && picture != null && sound != null) {
                    // Android 8.0 writes reordered pictures late and leaves players no note of it, so the sound waits as long.
                    sound.shift -= reorderDelay(times(picture.source, extractors))
                }

                val file = File(folder, "finished." + if (picture == null && container == Container.MP4) "m4a" else container.extension)
                output = file
                val work = currentCoroutineContext()[SpaceBudget.Work]
                work?.prepare()
                val writer = MediaMuxer(
                    file.path,
                    if (container == Container.MP4) MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 else MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
                )
                muxer = writer
                picture?.format?.let { if (it.containsKey(MediaFormat.KEY_ROTATION)) writer.setOrientationHint(it.getInteger(MediaFormat.KEY_ROTATION)) }
                for (track in tracks) track.output = writer.addTrack(track.format)
                writer.start()
                copy(tracks, writer, onProgress)
                writer.stop()
                work?.checkExternal()
                finished = true
                file
            } catch (e: IOException) {
                throw failure("Unreadable input", e, folder)
            } catch (e: IllegalArgumentException) {
                throw failure("Rejected by MediaMuxer", e, folder)
            } catch (e: IllegalStateException) {
                // CancellationException is an IllegalStateException too.
                currentCoroutineContext().ensureActive()
                throw failure("Rejected by MediaMuxer", e, folder)
            } finally {
                extractors.forEach { it.release() }
                try {
                    muxer?.release()
                } catch (_: IllegalStateException) {
                    // Releasing after a failed stop() reports the same failure again.
                }
                if (!finished) output?.delete()
            }
        }

    /** One extractor per track lets both be read in time order, even from separate files. */
    private fun track(file: File, prefix: String, extractors: MutableList<MediaExtractor>): Track? {
        val extractor = MediaExtractor().also { extractors += it }
        extractor.setDataSource(file.path)
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!mime.startsWith(prefix)) continue
            val codec = Codec.of(mime) ?: throw failure("Unknown codec $mime")
            extractor.selectTrack(index)
            return Track(file, extractor, format, codec)
        }
        return null
    }

    private fun align(tracks: List<Track>) {
        val shifts = shifts(tracks.map { it.start }, sameSource = tracks.distinctBy { it.source }.size == 1)
        tracks.zip(shifts) { track, shift -> track.shift = shift }
    }

    /** When the first pictures are shown, in the order they are stored. */
    private fun times(file: File, extractors: MutableList<MediaExtractor>): List<Long> = buildList {
        val track = track(file, "video/", extractors) ?: return@buildList
        while (size < REORDER_SCAN && !track.isDone) {
            add(track.extractor.sampleTime)
            track.extractor.advance()
        }
    }

    private suspend fun copy(tracks: List<Track>, muxer: MediaMuxer, onProgress: (Float) -> Unit) {
        val work = currentCoroutineContext()[SpaceBudget.Work]
        var buffer = ByteBuffer.allocateDirect(FIRST_BUFFER)
        val info = MediaCodec.BufferInfo()
        val duration = tracks.maxOf { if (it.format.containsKey(MediaFormat.KEY_DURATION)) it.format.getLong(MediaFormat.KEY_DURATION) else 0 }
        var reported = 0f
        while (true) {
            currentCoroutineContext().ensureActive()
            val track = tracks.filter { !it.isDone }.minByOrNull { it.time } ?: break
            buffer = fitted(track.extractor, buffer)
            val size = track.extractor.readSampleData(buffer, 0)
            if (size < 0) break
            work?.beforeWrite(size.toLong())
            val time = track.time
            val flags = if (track.extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val frames = if (track.codec == Codec.AAC) Adts.frames(buffer, size) else emptyList()
            if (frames.isEmpty()) {
                info.set(0, size, time, flags)
                muxer.writeSampleData(track.output, buffer, info)
            } else {
                frames.forEachIndexed { index, frame ->
                    info.set(frame.offset, frame.size, time + index * Adts.SAMPLES * 1_000_000L / track.format.getInteger(MediaFormat.KEY_SAMPLE_RATE), flags)
                    muxer.writeSampleData(track.output, buffer, info)
                }
            }
            if (duration > 0) {
                val fraction = (time.toFloat() / duration).coerceIn(0f, 1f)
                if (fraction - reported >= 0.02f) onProgress(fraction.also { reported = it })
            }
            track.extractor.advance()
        }
    }

    /** Returns a buffer that holds the next sample. A single 4K keyframe can be several megabytes. */
    private fun fitted(extractor: MediaExtractor, buffer: ByteBuffer): ByteBuffer {
        if (Build.VERSION.SDK_INT >= 28) {
            val size = extractor.sampleSize
            return if (size <= buffer.capacity()) buffer else ByteBuffer.allocateDirect((size + size / 4).toInt())
        }
        var fitted = buffer
        while (true) {
            try {
                extractor.readSampleData(fitted, 0)
                return fitted
            } catch (e: IllegalArgumentException) {
                if (fitted.capacity() >= LARGEST_BUFFER) throw e
                fitted = ByteBuffer.allocateDirect(fitted.capacity() * 2)
            }
        }
    }

    private fun failure(detail: String, cause: Exception? = null, folder: File? = null): EngineException {
        val full = folder != null && folder.usableSpace < 4L * 1024 * 1024
        return EngineException(if (full) EngineError.NO_SPACE else EngineError.COMBINE_FAILED, detail, cause)
    }

    companion object {
        private const val FIRST_BUFFER = 1024 * 1024
        private const val LARGEST_BUFFER = 32 * 1024 * 1024
        private const val CLOSE_ENOUGH_US = 1_000_000L
        private const val REORDER_SCAN = 300
        private const val STEP_US = 100L

        /**
         * How far to move each track so playback starts at zero. Tracks on one clock keep their offset.
         * Separate files whose clocks are far apart started on different ones, so each is moved on its own.
         */
        fun shifts(starts: List<Long>, sameSource: Boolean): List<Long> {
            val first = starts.min()
            val sharedClock = sameSource || starts.all { abs(it - first) <= CLOSE_ENOUGH_US }
            return if (sharedClock) starts.map { first } else starts
        }

        /** The longest any picture waits for one that is shown later but stored earlier, counted the way MPEG4Writer does. */
        fun reorderDelay(times: List<Long>): Long {
            var decoded = -STEP_US
            return times.maxOfOrNull { time ->
                decoded = maxOf(decoded + STEP_US, time)
                decoded - time
            } ?: 0
        }
    }
}

/**
 * Android's transport stream reader returns AAC with the ADTS header of every frame, several frames to a sample.
 * MediaMuxer would write those headers into the file as if they were sound.
 */
internal object Adts {
    class Frame(val offset: Int, val size: Int)

    /** Samples of sound per channel in one frame. */
    const val SAMPLES = 1024
    private const val HEADER = 7

    /** Finds the bare frames in [sample]. Empty when it has no headers, because plain AAC never starts with twelve set bits. */
    fun frames(sample: ByteBuffer, size: Int): List<Frame> = buildList {
        var at = 0
        fun byte(index: Int) = sample.get(at + index).toInt() and 0xFF
        while (at + HEADER <= size && byte(0) == 0xFF && byte(1) and 0xF0 == 0xF0) {
            val header = if (byte(1) and 1 == 1) HEADER else HEADER + 2
            val length = (byte(3) and 3 shl 11) or (byte(4) shl 3) or (byte(5) shr 5)
            if (length <= header || at + length > size) break
            add(Frame(at + header, length - header))
            at += length
        }
    }
}
