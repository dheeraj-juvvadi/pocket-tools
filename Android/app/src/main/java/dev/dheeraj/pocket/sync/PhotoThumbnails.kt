package dev.dheeraj.pocket.sync

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.util.LruCache
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.viewerThumbnail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private val thumbnailReads = Dispatchers.IO.limitedParallelism(3)

/** On this device the grid can draw the provider bitmap directly. The 54 KB
 * wire-format JPEG is only needed when sending a preview to another device. */
internal suspend fun Context.galleryBitmap(tile: MediaTile, edge: Int): ImageBitmap? = withContext(thumbnailReads) {
    val uri = tile.saved ?: tile.local ?: return@withContext null
    val item = tile.item
    val mime = if (item.kind == "video") "video/*" else "image/*"
    val file = PocketFile(uri, item.name, mime, item.date)
    val limit = edge.coerceIn(1, 900)
    val image = suspendCancellableCoroutine<Bitmap?> { request ->
        val cancel = CancellationSignal()
        request.invokeOnCancellation { cancel.cancel() }
        request.resumeWith(runCatching { viewerThumbnail(file, limit, cancel) })
    } ?: return@withContext null
    ensureActive()
    // Providers can round to a bigger sample. Bound the retained pixels as well.
    val largest = maxOf(image.width, image.height)
    val output = if (largest <= limit) image else Bitmap.createScaledBitmap(image,
        maxOf(1, image.width * limit / largest), maxOf(1, image.height * limit / largest), true)
    if (output !== image) image.recycle()
    output.prepareToDraw()
    output.asImageBitmap()
}

/** Scope decoded pixels to the open device/library. Never put them in saved
 * state, write them to disk or use this cache for full-resolution photos. */
internal class GalleryThumbnails {
    data class Key(val id: String, val version: Long, val album: String?, val uri: Uri?,
                   val embedded: Boolean, val preview: Int)
    private val budget = (Runtime.getRuntime().maxMemory() / 12).coerceIn(4L shl 20, 20L shl 20).toInt()
    data class Render(val image: ImageBitmap, val requested: Int)
    private val images = object : LruCache<Key, Render>(budget) {
        override fun sizeOf(key: Key, value: Render) = value.image.width * value.image.height * 4
    }
    fun get(key: Key) = images.get(key)?.image
    fun requested(key: Key) = images.get(key)?.requested ?: 0
    fun put(key: Key, image: ImageBitmap, edge: Int = maxOf(image.width, image.height)) {
        val old = images.get(key)
        if (old == null || old.image.width < image.width || old.image.height < image.height) {
            images.put(key, Render(image, edge))
        } else if (edge > old.requested) images.put(key, Render(old.image, edge))
    }
}

internal val LocalGalleryThumbnails = staticCompositionLocalOf<GalleryThumbnails?> { null }
internal val LocalGalleryOnline = compositionLocalOf { false }

internal fun MediaTile.thumbnailKey() = GalleryThumbnails.Key(
    item.id, item.seq, item.album, saved ?: local, item.image != null, preview
)

@Stable
internal class GalleryThumb(initial: ImageBitmap?) {
    var image by mutableStateOf(initial)
    var missing by mutableStateOf(false)
    val cached = initial != null
}

@Composable
internal fun rememberGalleryThumb(tile: MediaTile, sync: SiftSync, edge: Int, immediate: Boolean = false): GalleryThumb {
    val app = LocalContext.current.applicationContext
    val cache = LocalGalleryThumbnails.current
    val network = LocalGalleryOnline.current
    val file = tile.item
    val key = tile.thumbnailKey()
    // produceState's initial value is remembered across key changes. A new state
    // object here prevents even a single frame of the last tile on a recycled row.
    val state = remember(cache, key) { GalleryThumb(cache?.get(key)) }
    LaunchedEffect(state, edge, immediate, network) {
        if (state.image != null && (immediate || key.uri == null ||
                (cache?.requested(key) ?: 0) >= edge)) return@LaunchedEffect
        state.missing = false
        val size = edge.coerceIn(1, 1280)
        try {
            if (key.uri != null) {
                val local = app.galleryBitmap(tile, size)
                if (local != null) {
                    cache?.put(key, local, size)
                    state.image = cache?.get(key) ?: local
                }
                return@LaunchedEffect
            }
            if (state.image == null && file.image != null) {
                val small = withContext(thumbnailReads) { decodePreview(file.image, size) }
                if (small != null) {
                    state.image = small
                    cache?.put(key, small)
                    if (!immediate || file.album == null) return@LaunchedEffect
                }
            }
            // Let a fling pass before queuing remote packs. Opening a photo skips
            // this wait, including when the tap beat the grid's first decode.
            if (!immediate) delay(90)
            val picture = withContext(thumbnailReads) {
                val bytes = sync.thumbnail(tile) ?: return@withContext null
                ensureActive()
                decodePreview(bytes, size)
            }
            if (picture != null) {
                cache?.put(key, picture)
                state.image = picture
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A revoked provider grant or an offline pack affects this tile only.
        } catch (_: OutOfMemoryError) {
            // Keep the rest of the grid operable on low-memory devices.
        } finally {
            state.missing = state.image == null
        }
    }
    return state
}

@Composable
internal fun MediaPicture(tile: MediaTile, sync: SiftSync, modifier: Modifier, fit: Boolean = false,
                          edge: Int = if (fit) 1280 else 460, ground: Color = MaterialTheme.colorScheme.surfaceContainer) {
    val thumb = rememberGalleryThumb(tile, sync, edge, immediate = fit)
    val picture = thumb.image
    val opacity by animateFloatAsState(if (picture == null) 0f else 1f, tween(120), label = "Reveal thumbnail")
    Box(modifier.background(ground), contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture, null, Modifier.fillMaxSize().graphicsLayer {
            alpha = if (thumb.cached || fit) 1f else opacity
        }, contentScale = if (fit) ContentScale.Fit else ContentScale.Crop)
        else if (thumb.missing) Icon(if (tile.item.kind == "video") Icons.Outlined.Movie else Icons.Outlined.Image,
            null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
