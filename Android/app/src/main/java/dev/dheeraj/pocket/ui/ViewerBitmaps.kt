package dev.dheeraj.pocket.ui

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.video.letGo
import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt

/** Storage Access Framework providers need not implement loadThumbnail. */
internal fun Context.viewerThumbnail(file: PocketFile, edge: Int, signal: CancellationSignal? = null): Bitmap? {
    signal?.throwIfCanceled()
    val resolver = contentResolver
    if (file.mime == "application/pdf") {
        return resolver.openFileDescriptor(file.uri, "r")?.use { fd -> PdfRenderer(fd).use { it.viewerPage(0, edge) } }
    }
    val video = file.mime.startsWith("video/")
    if (!file.isPicture && !video) return null
    if (Build.VERSION.SDK_INT >= 29) {
        try {
            return resolver.loadThumbnail(file.uri, Size(edge, edge), signal)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (denied: SecurityException) {
            throw denied
        } catch (_: Exception) {
            // Fall through to a bounded read of the content URI itself.
            signal?.throwIfCanceled()
        }
    }
    if (file.isPicture) return resolver.viewerPhoto(file.uri, edge)
    if (Build.VERSION.SDK_INT < 27) return null // No scaled frame API on Android 8.0.
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(this, file.uri)
        retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge)
    } finally {
        retriever.letGo()
    }
}

/** Cap before decoding. Even the zoomed view never requests a camera-sized source bitmap. */
internal fun ContentResolver.viewerPhoto(uri: Uri, edge: Int): Bitmap {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(this, uri)) { decoder, info, _ ->
            val size = info.size
            val scale = minOf(1.0, edge.toDouble() / max(size.width, size.height))
            decoder.setTargetSize(max(1, (size.width * scale).roundToInt()), max(1, (size.height * scale).roundToInt()))
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    check(options.outWidth > 0 && options.outHeight > 0)
    while (max(options.outWidth, options.outHeight).toLong() > edge.toLong() * options.inSampleSize) {
        options.inSampleSize *= 2
    }
    options.inJustDecodeBounds = false
    val bitmap = checkNotNull(openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) })
    val exif = runCatching { openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
    if (exif == null || (!exif.isFlipped && exif.rotationDegrees == 0)) return bitmap
    val transform = Matrix().apply {
        if (exif.isFlipped) postScale(-1f, 1f)
        postRotate(exif.rotationDegrees.toFloat())
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

/** PdfRenderer allows one open page. Closing the document takes the same lock, off the UI thread. */
internal fun PdfRenderer.viewerPage(index: Int, edge: Int): Bitmap = synchronized(this) {
    openPage(index).use { page ->
        val scale = edge.toDouble() / max(page.width, page.height).coerceAtLeast(1)
        val width = (page.width * scale).roundToInt().coerceIn(1, edge)
        val height = (page.height * scale).roundToInt().coerceIn(1, edge)
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.WHITE)
            page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
    }
}
