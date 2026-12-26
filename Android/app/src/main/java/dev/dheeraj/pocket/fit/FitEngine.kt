package dev.dheeraj.pocket.fit

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.net.Uri
import android.provider.OpenableColumns
import dev.dheeraj.pocket.extras.ExtraShareProvider
import dev.dheeraj.pocket.photo.Dimensions
import dev.dheeraj.pocket.photo.Frame
import dev.dheeraj.pocket.photo.PhotoFiles
import dev.dheeraj.pocket.photo.PhotoSource
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class FitInput(val photo: PhotoSource, val originalBytes: Long?)
internal data class FitOutput(val request: FitSpec, val encoded: FitBytes, val preview: Bitmap) {
    val filename = "Photo-${encoded.size.w}x${encoded.size.h}-${request.kb}KB.jpg"

    fun checkedBytes(): ByteArray {
        check(encoded.data.size in 1..request.maxBytes)
        check(request.fixed == null || encoded.size == request.fixed)
        return encoded.data
    }
}

internal object FitEngine {
    suspend fun open(resolver: ContentResolver, uri: Uri): FitInput {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Invalid image source")
        val image = PhotoFiles.open(resolver, uri)
        val measured = try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { n -> n > 0 } else null
            }
        } catch (_: Exception) { null }
        // Some cloud pickers report no size. Never present an estimate as the original file size.
        val length = measured ?: try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { bytes -> bytes > 0 } }
        } catch (_: Exception) { null }
        // A pipe provider can still supply the image even when it reports neither length nor statSize.
        val job = currentCoroutineContext()
        val streamed = if (length == null) try {
            resolver.openInputStream(uri)?.use { input ->
                val chunk = ByteArray(64 * 1024)
                var bytes = 0L
                while (true) {
                    job.ensureActive()
                    val n = input.read(chunk)
                    if (n <= 0) break
                    bytes += n
                }
                bytes.takeIf { it > 0 }
            }
        } catch (_: IOException) { null } else null
        return FitInput(image, length ?: streamed)
    }

    private data class Raster(val bitmap: Bitmap, val orientation: Int)

    private fun inputRaster(
        resolver: ContentResolver, photo: PhotoSource, target: Dimensions, spec: FitSpec, budget: Long
    ): Raster {
        val rect = placement(photo.size, target, spec)
        val needed = min(photo.size.longest.toFloat(), max(rect.width, rect.height))
        if (needed <= max(photo.preview.width, photo.preview.height)) return Raster(photo.preview, 1)
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            inScaled = false
            inSampleSize = 1
            while (photo.raw.longest / inSampleSize >= 2 * needed ||
                photo.raw.pixels / inSampleSize / inSampleSize > budget) {
                inSampleSize *= 2
            }
        }
        // Only pay to reopen the original if it would add real detail to this output.
        if (photo.raw.longest / options.inSampleSize <= max(photo.preview.width, photo.preview.height)) {
            return Raster(photo.preview, 1)
        }
        val decoded = resolver.openInputStream(photo.uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Unable to reopen the original.")
        return Raster(decoded, photo.orientation)
    }

    private fun render(input: Raster, size: Dimensions, spec: FitSpec): Bitmap {
        val raw = Dimensions(input.bitmap.width, input.bitmap.height)
        val upright = raw.turned(if (input.orientation in 5..8) 1 else 0)
        val rect = placement(upright, size, spec)
        val matrix = PhotoFiles.projection(raw, input.orientation, Frame(), upright).apply {
            postScale(rect.width / upright.w, rect.height / upright.h)
            postTranslate(rect.left, rect.top)
        }
        val result = Bitmap.createBitmap(size.w, size.h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(input.bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        return result
    }

    /**
     * Encode only upright pixels, omitting source metadata. Retain one raster across quality trials.
     * A borrowed master stays alive for resizes. Every other raster belongs to this method.
     */
    suspend fun measuredJpeg(
        spec: FitSpec, start: Dimensions, master: Bitmap? = null, render: (Dimensions) -> Bitmap
    ): FitBytes {
        val job = currentCoroutineContext()
        var frame: Bitmap? = null
        fun release() {
            if (frame !== master) frame?.recycle()
            frame = null
        }
        try {
            return FitSearch.find(spec, start) { size, quality ->
                job.ensureActive()
                if (size.w != frame?.width || size.h != frame?.height) {
                    release()
                    frame = render(size)
                }
                val buffer = TrialBuffer(spec.maxBytes)
                if (!requireNotNull(frame).compress(Bitmap.CompressFormat.JPEG, quality, buffer)) {
                    throw IOException("JPEG encoding failed.")
                }
                job.ensureActive()
                buffer.finish()
            }
        } finally {
            release()
        }
    }

    suspend fun prepare(resolver: ContentResolver, input: FitInput, spec: FitSpec): FitOutput {
        val job = currentCoroutineContext()
        job.ensureActive()
        val heap = Runtime.getRuntime().maxMemory()
        val budget = (heap / 20).coerceIn(2_000_000L, 8_500_000L)
        val first = spec.startingSize(input.photo.size, budget)
        if (first.pixels > heap / 12) throw FitLimit("Use a smaller pixel size on this phone.")
        val source = inputRaster(resolver, input.photo, first, spec, budget)
        val initial = if (spec.fixed != null) first else first.limited(max(source.bitmap.width, source.bitmap.height))
        val encoded = try {
            measuredJpeg(spec, initial) { render(source, it, spec) }
        } finally {
            if (source.bitmap !== input.photo.preview) source.bitmap.recycle()
        }
        job.ensureActive()
        val decode = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (encoded.size.longest / inSampleSize > 900) inSampleSize *= 2
        }
        val proof = BitmapFactory.decodeByteArray(encoded.data, 0, encoded.data.size, decode)
            ?: throw IOException("JPEG verification failed.")
        return FitOutput(spec, encoded, proof).also { it.checkedBytes() }
    }

    fun save(resolver: ContentResolver, input: FitInput, output: FitOutput, uri: Uri): String {
        val bytes = output.checkedBytes()
        return save(resolver, input.photo.uri, uri, output.filename, bytes.size.toLong()) { it.write(bytes) }
    }

    internal fun save(resolver: ContentResolver, original: Uri, uri: Uri, filename: String, size: Long,
                      write: (java.io.OutputStream) -> Unit): String {
        if (uri == original || uri.scheme != ContentResolver.SCHEME_CONTENT) {
            throw FitLimit("Choose a different file to protect the original.")
        }
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("Save location unavailable.")
        stream.use(write)
        val storedSize = runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it >= 0 }
        }.getOrNull()
        if (storedSize != null && storedSize != size) {
            throw FitLimit("The saved size changed. Choose another folder or share the verified copy.")
        }
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }?.takeIf { !it.isNullOrBlank() } ?: filename
        } catch (_: Exception) { filename }
    }

    /** Keep only explicitly shared copies in the existing, read-only output provider. */
    fun share(context: Context, output: FitOutput): Uri {
        val bytes = output.checkedBytes()
        val root = ExtraShareProvider.outputRoot(context)
        val expired = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith("fit-") && it.lastModified() < expired }
            ?.forEach { it.deleteRecursively() }
        val dir = File(root, "fit-" + UUID.randomUUID())
        if (!dir.mkdirs()) throw IOException("No space for a shared copy.")
        try {
            val copy = File(dir, output.filename)
            copy.writeBytes(bytes)
            if (copy.length() != bytes.size.toLong()) throw IOException("Shared copy is incomplete.")
            return ExtraShareProvider.uriFor(context, copy) ?: throw IOException("Sharing is unavailable.")
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }
}
