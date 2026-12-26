package dev.dheeraj.pocket.video

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.dheeraj.pocket.storage.PocketSpace
import dev.dheeraj.pocket.storage.SpaceBudget
import dev.dheeraj.pocket.storage.SpaceFull
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A finished result that is still in the app's own cache. */
internal class Draft(val file: File, val mime: String, val facts: String, val poster: Bitmap?)

/** A result in the place the person chose. */
internal class Saved(val uri: Uri, val name: String, val mime: String, val bytes: Long, val facts: String, val poster: Bitmap?)

/**
 * Makes the results. Each one is built in the cache first and only then copied to its destination, so a failure never
 * leaves half a video where someone keeps their files.
 */
internal class Exporter(private val context: Context) {
    private val resolver = context.contentResolver
    private val folder get() = File(context.cacheDir, "video-work").apply { mkdirs() }

    /** Finds a file type this phone can write the picture into, and says whether the sound fits in it too. */
    fun wrapper(video: MediaFormat, audio: MediaFormat?): Pair<Wrapper, Boolean>? {
        val kinds = Tracks.wrappers(video.getString(MediaFormat.KEY_MIME).orEmpty())
        if (audio != null) kinds.firstOrNull { takes(it, video, audio) }?.let { return it to true }
        return kinds.firstOrNull { takes(it, video) }?.let { it to false }
    }

    private fun takes(kind: Wrapper, vararg formats: MediaFormat): Boolean {
        val probe = File.createTempFile("probe", null, folder)
        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(probe.path, kind.muxer)
            for (format in formats) muxer.addTrack(format)
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            muxer?.letGo()
            probe.delete()
        }
    }

    /** Copies the encoded picture, sound or both, as [tool] asks. [startUs] is a keyframe and [endUs] a clean end. */
    suspend fun copy(source: VideoSource, film: Film, tool: VideoTool, startUs: Long?, endUs: Long?, onProgress: (Float) -> Unit): Draft =
        withContext(Dispatchers.IO) {
            val wrapper = if (tool == VideoTool.Audio) Wrapper.M4a else film.wrapper ?: throw film.cannotWrite()
            val needed = (film.bytes ?: 0) / film.lengthUs.toDouble() * ((endUs ?: film.lengthUs) - (startUs ?: 0))
            if (tool != VideoTool.Audio) makeSureItFits(needed.toLong(), wrapper)
            val range = CopyRange(
                video = film.picture.index.takeIf { tool != VideoTool.Audio },
                audio = film.sound?.index.takeIf { tool == VideoTool.Audio || tool == VideoTool.Trim && film.soundFits },
                startUs, endUs,
            )
            val from = startUs ?: film.firstUs
            val span = ((endUs ?: film.lengthUs) - from).coerceAtLeast(1)
            var reported = 0f
            building(wrapper.extension, if (tool == VideoTool.Audio) 0L else needed.toLong()) { file, work ->
                remux(currentCoroutineContext(), source, file, wrapper, film.rotation, range, work) { time ->
                    val fraction = ((time - from).toFloat() / span).coerceIn(0f, 1f)
                    if (fraction - reported >= 0.01f) onProgress(fraction.also { reported = it })
                }
                describe(file, wrapper)
            }
        }

    private fun remux(
        job: CoroutineContext, source: VideoSource, out: File, wrapper: Wrapper, rotation: Int, wanted: CopyRange,
        work: SpaceBudget.Work, onTime: (Long) -> Unit,
    ) {
        // A track without a single sample can't be written, so sound that only starts later is left out.
        val range = if (wanted.video != null && wanted.audio != null && !hasSamples(source, wanted.audio, wanted.startUs ?: 0, wanted.endUs))
            CopyRange(wanted.video, null, wanted.startUs, wanted.endUs) else wanted
        val tracks = listOfNotNull(range.video, range.audio)
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            source.open().use { file ->
                extractor.setDataSource(file)
                val writer = MediaMuxer(out.path, wrapper.muxer).also { muxer = it }
                if (range.video != null) writer.setOrientationHint(rotation / 90 * 90)
                var largest = 0
                val outputs = tracks.associateWith { track ->
                    val format = extractor.getTrackFormat(track)
                    largest = maxOf(largest, format.number(MediaFormat.KEY_MAX_INPUT_SIZE)?.toInt() ?: 0)
                    writer.addTrack(format)
                }
                tracks.forEach(extractor::selectTrack)
                if (range.startUs != null) extractor.seekTo(range.startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                writer.start()
                val info = MediaCodec.BufferInfo()
                val tally = copySamples(
                    ExtractorReader(extractor) { job.ensureActive() }, range, SampleBuffer(largest),
                    sink = { track, data, size, time, keyframe ->
                        work.beforeWrite(size.toLong())
                        info.set(0, size, time, if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        writer.writeSampleData(outputs.getValue(track), data, info)
                    },
                    onTime = onTime,
                )
                if (tally.video + tally.audio == 0) throw VideoProblem("There was nothing to copy in that part of the video.")
                writer.stop()
            }
        } finally {
            extractor.release()
            muxer?.letGo()
        }
    }

    private fun hasSamples(source: VideoSource, track: Int, fromUs: Long, toUs: Long?): Boolean {
        val extractor = MediaExtractor()
        try {
            return source.open().use { file ->
                extractor.setDataSource(file)
                extractor.selectTrack(track)
                extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (extractor.sampleTrackIndex >= 0 && extractor.sampleTime < fromUs) extractor.advance()
                extractor.sampleTrackIndex >= 0 && (toUs == null || extractor.sampleTime < toUs)
            }
        } finally {
            extractor.release()
        }
    }

    /** Reads the new file back, which also proves that it can be opened. */
    private fun describe(file: File, wrapper: Wrapper): Draft {
        val extractor = MediaExtractor()
        val lengthUs = try {
            extractor.setDataSource(file.path)
            (0 until extractor.trackCount).maxOf { extractor.getTrackFormat(it).number(MediaFormat.KEY_DURATION)?.toLong() ?: 0 }
        } finally {
            extractor.release()
        }
        return Draft(file, wrapper.mime, Clock.length(lengthUs), if (wrapper == Wrapper.M4a) null else poster(file))
    }

    private fun poster(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.sized(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, POSTER, POSTER)
        } catch (_: RuntimeException) {
            null
        } finally {
            retriever.letGo()
        }
    }

    /** Decodes the frame at [timeUs] at full size. */
    suspend fun picture(source: VideoSource, timeUs: Long): Draft = withContext(Dispatchers.IO) {
        val frame = source.open().use { file ->
            val retriever = MediaMetadataRetriever()
            try {
                retriever.open(file)
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            } finally {
                retriever.letGo()
            }
        } ?: throw VideoProblem("Android couldn’t decode this frame. Try the one before or after it.")
        currentCoroutineContext().ensureActive()
        building("jpg") { file, work ->
            var exceeded = false
            val done = file.outputStream().use { output ->
                val bounded = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        try { work.beforeWrite(length.toLong()) }
                        catch (e: SpaceFull) { exceeded = true; throw IOException(e) }
                        output.write(bytes, offset, length)
                    }
                }
                frame.compress(Bitmap.CompressFormat.JPEG, 95, bounded)
            }
            if (exceeded) throw SpaceFull()
            if (!done) throw IOException("JPEG encoder refused")
            val scale = minOf(1f, POSTER / maxOf(frame.width, frame.height).toFloat())
            val poster = Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true)
            Draft(file, "image/jpeg", "${frame.width} × ${frame.height}", poster)
        }
    }

    private suspend fun building(
        extension: String, expected: Long = 0, build: suspend (File, SpaceBudget.Work) -> Draft,
    ): Draft {
        val file = File.createTempFile("video", ".$extension", folder)
        var finished = false
        try {
            return PocketSpace.budget(context).open(file).use { work ->
                work.prepare(expected)
                val draft = build(file, work)
                work.checkExternal()
                finished = true
                draft
            }
        } catch (e: SpaceFull) {
            throw VideoProblem("This export needs more temporary space than Pocket can use. Try a shorter clip.", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw explain(e)
        } catch (e: RuntimeException) {
            throw explain(e)
        } catch (e: OutOfMemoryError) {
            throw VideoProblem("This video’s frames are too large for the memory that is free right now.", e)
        } finally {
            if (!finished) file.delete()
        }
    }

    /** Copies [draft] to a document made for it. That document is removed again if the copy can't be completed. */
    suspend fun deliver(draft: Draft, to: Uri, original: VideoSource, onProgress: (Float) -> Unit): Saved = withContext(Dispatchers.IO) {
        var spoiled = false
        try {
            if (isSameFile(to, original)) throw VideoProblem("That is the original video. Save under another name to keep it.")
            val total = draft.file.length()
            openForWriting(to).use { out ->
                spoiled = true
                draft.file.inputStream().use { input ->
                    val chunk = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(chunk)
                        if (count < 0) break
                        out.write(chunk, 0, count)
                        copied += count
                        onProgress(copied.toFloat() / total)
                    }
                }
            }
            val (name, size) = resolver.nameAndSize(to)
            if (size != null && size in 1 until total) throw IOException("Only $size of $total bytes arrived")
            spoiled = false
            try {
                resolver.takePersistableUriPermission(to, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Some places only lend a file for now.
            }
            Saved(to, name ?: draft.file.name, draft.mime, total, draft.facts, draft.poster)
        } catch (e: IOException) {
            throw explain(e, "Pocket couldn’t write to that place. Choose another one.")
        } catch (e: SecurityException) {
            throw explain(e, "Pocket isn’t allowed to write to that place. Choose another one.")
        } finally {
            if (spoiled) discard(to)
        }
    }

    /** Removes a document that was made for a result that never came. Anything with content in it stays. */
    fun abandon(document: Uri) {
        if (resolver.nameAndSize(document).second == 0L) discard(document)
    }

    private fun discard(document: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, document)
        } catch (_: Exception) {
            // The place doesn't allow it. An empty file is all that can be left.
        }
    }

    private fun openForWriting(to: Uri): OutputStream = try {
        resolver.openOutputStream(to, "wt")
    } catch (_: Exception) {
        // Not every place knows how to empty a file first.
        resolver.openOutputStream(to, "w")
    } ?: throw IOException("No stream")

    private fun isSameFile(document: Uri, original: VideoSource): Boolean = try {
        original.open().use { a ->
            resolver.openFileDescriptor(document, "r")?.use { b ->
                val first = Os.fstat(a.fileDescriptor)
                val second = Os.fstat(b.fileDescriptor)
                first.st_ino != 0L && first.st_ino == second.st_ino && first.st_dev == second.st_dev
            } ?: false
        }
    } catch (_: Exception) {
        document == original.uri
    }

    /** A second editor can open while a long export or a document picker is still active. */
    fun tidy(now: Long = System.currentTimeMillis()) {
        PocketSpace.budget(context).collect(now = now)
    }

    private fun makeSureItFits(bytes: Long, wrapper: Wrapper) {
        // Lifted in Android 11.
        if (Build.VERSION.SDK_INT < 30 && wrapper == Wrapper.Mp4 && bytes > LARGEST_BEFORE_11)
            throw VideoProblem("This phone’s version of Android can’t write videos over 4 GB. Choose a shorter part.")
        if (folder.usableSpace < bytes + SPARE)
            throw VideoProblem("There isn’t enough free space. This needs about ${Bytes.format(bytes + SPARE)} while it saves.")
    }

    private fun explain(e: Exception, otherwise: String = "Android couldn’t finish the file. The original video hasn’t changed."): VideoProblem {
        val full = generateSequence<Throwable>(e) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }
        return VideoProblem(if (full || folder.usableSpace < SPARE) "The phone ran out of free space. Clear some and try again." else otherwise, e)
    }

    private companion object {
        const val POSTER = 1080
        const val SPARE = 24_000_000L
        const val LARGEST_BEFORE_11 = 4_200_000_000L
    }
}

internal fun Film.cannotWrite() =
    VideoProblem("This phone can’t write ${Tracks.codec(picture.mime)} video into a new file, so Pocket can’t cut or mute this one.")

private fun MediaMuxer.letGo() = try {
    release()
} catch (_: IllegalStateException) {
    // It stops itself first, which fails again if stopping already failed.
}
