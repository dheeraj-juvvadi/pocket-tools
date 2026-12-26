package dev.dheeraj.pocket.download.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.security.NetworkSecurityPolicy
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.download.engine.Http
import dev.dheeraj.pocket.download.engine.Links
import dev.dheeraj.pocket.download.engine.MovieProbe
import dev.dheeraj.pocket.ui.PocketArt
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Bounded memory only. The engine's platform HTTP reader also closes sockets on cancellation. */
internal object MediaArtwork {
    private const val MAX_INPUT = 3 * 1024 * 1024
    private val parallel = Semaphore(3)
    private val http = Http(
        allowsCleartext = { NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(it) },
        connectTimeout = 6_000, readTimeout = 8_000
    )
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun cached(url: String, large: Boolean): Bitmap? =
        cache.get("cover:$url") ?: if (large) null else cache.get("row:$url")

    suspend fun load(url: String, large: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        val web = Links.normalize(url) ?: return@withContext null
        parallel.withPermit {
            cached(url, large)?.let { return@withPermit it }
            val bytes = http.get(web, headers = mapOf("Accept" to "image/*")) { reply ->
                if ((reply.length ?: 0) > MAX_INPUT ||
                    reply.mime?.let { !it.startsWith("image/") && it != "application/octet-stream" } == true
                ) return@get null
                val buffer = ByteArray(16 * 1024)
                val output = ByteArrayOutputStream(reply.length?.toInt() ?: buffer.size)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = reply.body.read(buffer)
                    if (read < 0) break
                    if (output.size() + read > MAX_INPUT) return@get null
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            } ?: return@withPermit null
            currentCoroutineContext().ensureActive()
            decode(bytes, large)?.also { bitmap ->
                bitmap.prepareToDraw()
                cache.put(if (large) "cover:$url" else "row:$url", bitmap)
            }
        }
    }

    private val videoDecoder = Semaphore(1)

    /** On older phones a full-resolution frame could cost tens of MB. Keep the illustration there. */
    suspend fun firstFrame(probe: MovieProbe): Bitmap? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 27) return@withContext null
        videoDecoder.withPermit {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(object : MediaDataSource() {
                    override fun close() = Unit
                    override fun getSize() = probe.size
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
                        probe.read(position, buffer, offset, size)
                })
                currentCoroutineContext().ensureActive()
                reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 920, 760)
                    ?.apply { prepareToDraw() }
            } finally {
                reader.release()
            }
        }
    }

    internal fun decode(bytes: ByteArray, large: Boolean): Bitmap? {
        if (bytes.isEmpty() || bytes.size > MAX_INPUT) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..32_768 || options.outHeight !in 1..32_768) return null
        val edge = if (large) 1536 else 384
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > edge) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}

@Composable
internal fun rememberArtwork(url: String?, large: Boolean = false, probe: MovieProbe? = null): ImageBitmap? {
    if (url.isNullOrBlank() && probe == null) return null
    var bitmap by remember(url, large, probe) { mutableStateOf(url?.let { MediaArtwork.cached(it, large) }) }
    LaunchedEffect(url, large, probe) {
        if (bitmap != null) return@LaunchedEffect
        try {
            // A fling should not start a network request for every passing row.
            if (!large) delay(90)
            bitmap = if (!url.isNullOrBlank()) MediaArtwork.load(url, large)
                else probe?.let { MediaArtwork.firstFrame(it) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Artwork is optional. Never fail the transfer or display a link from the exception.
        } catch (_: OutOfMemoryError) {
            // Fall back to the media type at memory pressure.
        }
    }
    return remember(bitmap) { bitmap?.asImageBitmap() }
}

@Composable
internal fun Thumbnail(url: String?, audio: Boolean, modifier: Modifier) {
    val artwork = rememberArtwork(url)
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.clip(RoundedCornerShape(13.dp)).background(colors.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        if (artwork != null) {
            Image(artwork, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            PocketArt(if (audio) "audio" else "video", Modifier.size(42.dp))
        }
    }
}
