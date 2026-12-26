package dev.dheeraj.pocket.video

import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Decodes small pictures for the film strip. One at a time, so a long video never fills the memory. */
internal class Stills(source: VideoSource) {
    private val file = source.open()
    private val retriever = MediaMetadataRetriever()
    private val turn = Mutex()
    private var open = true

    init {
        try {
            retriever.open(file)
        } catch (e: RuntimeException) {
            letGo()
            throw e
        }
    }

    /**
     * A picture near [timeUs] that fits in [width] by [height]. The closest keyframe is quick. An [exact] one also has to
     * decode everything since its keyframe. Null when the phone can't decode it.
     */
    suspend fun near(timeUs: Long, width: Int, height: Int, exact: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        turn.withLock {
            if (!open) return@withLock null
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            try {
                retriever.sized(timeUs, option, width, height)
            } catch (_: RuntimeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    /** Closing has to wait for a picture that is being decoded, so it happens on another thread. */
    fun close() {
        CoroutineScope(Dispatchers.IO).launch { turn.withLock { if (open) letGo() } }
    }

    private fun letGo() {
        open = false
        retriever.letGo()
        file.close()
    }
}

internal fun MediaMetadataRetriever.open(file: AssetFileDescriptor) =
    if (file.declaredLength < 0) setDataSource(file.fileDescriptor)
    else setDataSource(file.fileDescriptor, file.startOffset, file.declaredLength)

/** Android 8.0 can only decode at full size, so there the picture is made smaller afterwards. */
internal fun MediaMetadataRetriever.sized(timeUs: Long, option: Int, width: Int, height: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= 27) return getScaledFrameAtTime(timeUs, option, width, height)
    val full = getFrameAtTime(timeUs, option) ?: return null
    val scale = minOf(width / full.width.toFloat(), height / full.height.toFloat())
    if (scale >= 1f) return full
    val small = Bitmap.createScaledBitmap(full, (full.width * scale).toInt().coerceAtLeast(1), (full.height * scale).toInt().coerceAtLeast(1), true)
    if (small !== full) full.recycle()
    return small
}

internal fun MediaMetadataRetriever.letGo() = try {
    release()
} catch (_: IOException) {
    // Nothing is left to close.
}
