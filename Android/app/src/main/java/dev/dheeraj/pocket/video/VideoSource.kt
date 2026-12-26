package dev.dheeraj.pocket.video

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

/** Something went wrong, in words that can be shown as they are. */
internal class VideoProblem(message: String, cause: Throwable? = null) : Exception(message, cause) {
    override val message: String get() = super.message.orEmpty()
}

/** A video someone picked. Every reader opens its own descriptor, because readers of one descriptor share a position. */
internal class VideoSource(private val context: Context, val uri: Uri) {
    private val resolver: ContentResolver = context.contentResolver

    init {
        // A share from another app must not reach files that belong to this one.
        val authority = uri.authority?.substringAfterLast('@')
        val own = authority != null && context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || own) throw VideoProblem("Pocket can’t open a video from there. Choose it from Files.")
    }

    fun open(): AssetFileDescriptor {
        val file = try {
            original() ?: resolver.openAssetFileDescriptor(uri, "r")
        } catch (e: SecurityException) {
            throw VideoProblem("Pocket no longer has access to this video. Choose it again.", e)
        } catch (e: FileNotFoundException) {
            throw VideoProblem("This video isn’t there any more. Choose another one.", e)
        } catch (e: RuntimeException) {
            throw VideoProblem("The app that keeps this video didn’t open it.", e)
        } ?: throw VideoProblem("The app that keeps this video didn’t open it.")
        try {
            Os.lseek(file.fileDescriptor, 0, OsConstants.SEEK_CUR)
        } catch (e: ErrnoException) {
            file.close()
            throw VideoProblem("This video can only be streamed from where it is. Save it to the phone first, then choose it again.", e)
        }
        return file
    }

    /** Android can hand out a converted copy of a video. Asks for the recording itself. */
    private fun original(): AssetFileDescriptor? {
        if (Build.VERSION.SDK_INT < 31 || uri.authority != MediaStore.AUTHORITY) return null
        val options = Bundle().apply { putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true) }
        return try {
            resolver.openTypedAssetFileDescriptor(uri, "video/*", options)
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /** Its name, and its size in bytes where that is known. */
    fun describe(): Pair<String?, Long?> {
        val (name, listed) = resolver.nameAndSize(uri)
        val size = listed ?: open().use { file ->
            if (file.length >= 0) file.length else try {
                Os.fstat(file.fileDescriptor).st_size
            } catch (_: ErrnoException) {
                null
            }
        }
        return name to size?.takeIf { it > 0 }
    }
}

internal fun ContentResolver.nameAndSize(uri: Uri): Pair<String?, Long?> = try {
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
        if (!row.moveToFirst()) null
        else {
            val name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getString)
            val size = row.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getLong)
            name to size
        }
    }
} catch (_: RuntimeException) {
    null
} ?: (null to null)

/** One track of a video, numbered as in the file. */
internal class FilmTrack(val index: Int, val mime: String, val facts: String, val bitRate: Int? = null)

/** What there is to know about a video before anything is decoded. */
internal class Film(
    val name: String?,
    val bytes: Long?,
    /** When the picture ends. */
    val lengthUs: Long,
    /** The first keyframe, where an untouched clip starts. */
    val firstUs: Long,
    /** The usual time from one frame to the next. */
    val frameUs: Long,
    /** As shown, with rotation applied. */
    val width: Int,
    val height: Int,
    val rotation: Int,
    val picture: FilmTrack,
    val sound: FilmTrack?,
    /** The file type a copy of the picture can go into. Null when this phone can't write its format. */
    val wrapper: Wrapper?,
    /** Whether that file can hold the sound too. */
    val soundFits: Boolean,
) {
    val pixels get() = "$width × $height"
}

/** Reads track headers. [wrapper] finds a file type that takes a picture track, with its sound where there is any. */
internal fun VideoSource.read(wrapper: (MediaFormat, MediaFormat?) -> Pair<Wrapper, Boolean>?): Film {
    val (name, bytes) = describe()
    val extractor = MediaExtractor()
    try {
        return open().use { file ->
            extractor.setDataSource(file)
            val formats = List(extractor.trackCount, extractor::getTrackFormat)
            val mimes = formats.map { it.getString(MediaFormat.KEY_MIME).orEmpty() }
            val picture = Tracks.video(mimes) ?: throw VideoProblem("There’s no picture in this file, so there’s nothing to work with.")
            val sound = Tracks.audio(mimes)
            val format = formats[picture]
            extractor.selectTrack(picture)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            if (extractor.sampleTrackIndex < 0) throw VideoProblem("This video has no frames in it. It may not have been saved completely.")
            val first = extractor.sampleTime
            val length = format.number(MediaFormat.KEY_DURATION)?.toLong()?.takeIf { it > first }
                ?: throw VideoProblem("This video doesn’t say how long it is. It may not have been saved completely.")
            val rotation = ((format.number(MediaFormat.KEY_ROTATION)?.toInt() ?: 0) % 360 + 360) % 360
            val rate = format.number(MediaFormat.KEY_FRAME_RATE)?.toDouble()?.takeIf { it in 1.0..1000.0 }
            val (width, height) = format.shownSize(rotation)
            val target = wrapper(format, sound?.let(formats::get))
            Film(
                name, bytes, length, first,
                frameUs = (1e6 / (rate ?: 30.0)).toLong(),
                width, height, rotation,
                picture = FilmTrack(
                    picture, mimes[picture],
                    listOfNotNull(Tracks.codec(mimes[picture]), "$width × $height", rate?.let { "${it.toInt()} fps" }).joinToString(", "),
                    format.number(MediaFormat.KEY_BIT_RATE)?.toInt(),
                ),
                sound = sound?.let { index ->
                    val track = formats[index]
                    FilmTrack(
                        index, mimes[index],
                        listOfNotNull(
                            Tracks.codec(mimes[index]),
                            track.number(MediaFormat.KEY_CHANNEL_COUNT)?.toInt()?.takeIf { it > 0 }?.let(Tracks::channels),
                            track.number(MediaFormat.KEY_SAMPLE_RATE)?.toInt()?.takeIf { it > 0 }?.let(Tracks::sampleRate),
                        ).joinToString(", "),
                        track.number(MediaFormat.KEY_BIT_RATE)?.toInt(),
                    )
                },
                wrapper = target?.first,
                soundFits = target?.second ?: false,
            )
        }
    } catch (e: IOException) {
        throw VideoProblem("Android can’t read this video. It may be damaged, or in a format this phone doesn’t know.", e)
    } catch (e: RuntimeException) {
        throw VideoProblem("Android can’t read this video. It may be damaged, or in a format this phone doesn’t know.", e)
    } finally {
        extractor.release()
    }
}

/** Some keys are whole numbers in one file and fractions in another. */
internal fun MediaFormat.number(key: String): Number? = when {
    !containsKey(key) -> null
    Build.VERSION.SDK_INT >= 29 -> getNumber(key)
    key == MediaFormat.KEY_DURATION -> getLong(key)
    else -> try {
        getInteger(key)
    } catch (_: ClassCastException) {
        getFloat(key)
    }
}

/** The size people see, which differs from the stored one when a video is turned or its pixels aren't square. */
private fun MediaFormat.shownSize(rotation: Int): Pair<Int, Int> {
    val across = number("sar-width")?.toDouble() ?: 1.0
    val down = number("sar-height")?.toDouble() ?: 1.0
    val height = (number(MediaFormat.KEY_HEIGHT)?.toInt() ?: 0).coerceAtLeast(1)
    val stored = (number(MediaFormat.KEY_WIDTH)?.toInt() ?: 0).coerceAtLeast(1)
    val width = if (across > 0 && down > 0) (stored * across / down).toInt().coerceAtLeast(1) else stored
    return if (rotation % 180 == 90) height to width else width to height
}

internal class ExtractorReader(private val extractor: MediaExtractor, private val onSample: () -> Unit = {}) : SampleReader {
    override val track get() = extractor.sampleTrackIndex
    override val timeUs get() = extractor.sampleTime
    override val keyframe get() = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
    override val size get() = if (Build.VERSION.SDK_INT >= 28) extractor.sampleSize else -1

    override fun read(into: ByteBuffer) = extractor.readSampleData(into, 0)

    override fun advance(): Boolean {
        onSample()
        return extractor.advance()
    }
}
