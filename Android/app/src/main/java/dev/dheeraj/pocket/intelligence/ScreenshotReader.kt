package dev.dheeraj.pocket.intelligence

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.dheeraj.pocket.extras.FoundCode
import dev.dheeraj.pocket.extras.QrReader
import dev.dheeraj.pocket.scan.awaitScanResult
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object ScreenshotReader {
    private const val maxEdge = 1760
    private const val maxPixels = 1_600_000

    suspend fun read(context: Context, uri: Uri): List<ScreenshotSuggestion> = withContext(Dispatchers.Default) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext emptyList()
        val image = optional { withContext(Dispatchers.IO) { decode(context.contentResolver, uri) } }
            ?: return@withContext emptyList()
        val recognised = async { optional { withTimeoutOrNull(4_000L) { text(context, image) } } }
        val codes = optional { codes(image) }.orEmpty()
        // An ML Kit task may still own the image if the UI was cancelled. Let it release the bitmap.
        ScreenshotInsights.suggest(recognised.await().orEmpty(), codes)
    }

    /** Passive analysis only uses the reader when Play services already has its model. */
    private suspend fun text(context: Context, image: Bitmap): String? {
        val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            if (dev.dheeraj.pocket.BuildConfig.FLAVOR == "lite") {
                val status = withTimeoutOrNull(1_000L) {
                    ModuleInstall.getClient(context).areModulesAvailable(reader).awaitScanResult()
                }
                if (status?.areModulesAvailable() != true) return null
            }
            return reader.process(InputImage.fromBitmap(image, 0)).awaitScanResult().text
        } finally {
            reader.close()
        }
    }

    private suspend fun codes(image: Bitmap): List<FoundCode> {
        val scope = currentCoroutineContext()
        scope.ensureActive()
        val scale = minOf(1f, 960f / max(image.width, image.height))
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(image, width, height, true)
        val pixels = IntArray(width * height)
        try {
            small.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            if (small !== image) small.recycle()
        }
        return QrReader.read(pixels, width, height) { scope.ensureActive() }
    }

    private fun decode(resolver: ContentResolver, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                val scale = minOf(1.0, maxEdge.toDouble() / max(w, h), sqrt(maxPixels.toDouble() / w / h))
                decoder.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inSampleSize = 1
        }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth < 1 || options.outHeight < 1) return null
        options.inJustDecodeBounds = false
        val pixels = options.outWidth.toLong() * options.outHeight
        while (max(options.outWidth, options.outHeight) / options.inSampleSize > maxEdge ||
            pixels / options.inSampleSize / options.inSampleSize > maxPixels) options.inSampleSize *= 2
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val exif = runCatching { resolver.openInputStream(uri)?.use { ExifInterface(it) } }.getOrNull()
        if (exif == null || !exif.isFlipped && exif.rotationDegrees == 0) return raw
        val transform = Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, transform, true)
            .also { if (it !== raw) raw.recycle() }
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    } catch (_: OutOfMemoryError) {
        // Unsupported or unusually large media must leave the normal file actions accessible.
        null
    }
}
