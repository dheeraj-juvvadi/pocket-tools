package dev.dheeraj.pocket.photo

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import dev.dheeraj.pocket.fit.FitDraft
import dev.dheeraj.pocket.fit.FitEngine
import dev.dheeraj.pocket.fit.FitLimit
import dev.dheeraj.pocket.fit.FitSpec
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.Serializable
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class PhotoSource(
    val uri: Uri, val name: String, val raw: Dimensions, val orientation: Int,
    val preview: Bitmap, val draft: Bitmap, val baseline: Histogram
) {
    val size = raw.turned(if (orientation in 5..8) 1 else 0)
    val stem = name.substringBeforeLast('.').take(90).ifBlank { "Photo" }
}

internal data class PhotoPreview(val image: Bitmap, val before: Bitmap, val histogram: Histogram)
internal data class PhotoCopy(val uri: Uri, val name: String, val mime: String, val size: Dimensions, val bytes: Long)

internal enum class PhotoFormat(val label: String, val extension: String, val mime: String) {
    Jpeg("JPEG", "jpg", "image/jpeg"), Png("PNG", "png", "image/png"), WebP("WebP", "webp", "image/webp");

    @Suppress("DEPRECATION")
    val codec: Bitmap.CompressFormat get() = when (this) {
        Jpeg -> Bitmap.CompressFormat.JPEG
        Png -> Bitmap.CompressFormat.PNG
        WebP -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    }
}

internal data class ExportOptions(
    val format: PhotoFormat = PhotoFormat.Jpeg,
    val quality: Int = 94,
    val longest: Int = Int.MAX_VALUE,
    val kb: Int? = null,
    val mb: Boolean = false
) : Serializable {
    val limit get() = kb?.takeIf { format == PhotoFormat.Jpeg }?.let { FitSpec(it) }
    fun draft() = FitDraft(limit = (kb ?: 100).toString()).switchUnit(mb)

    fun size(full: Dimensions): Dimensions {
        // Reserve room for previews, codec buffers and the rest of the app. Use one large output
        // bitmap and bounded source tiles. Display these exact dimensions before export.
        val pixelBudget = ((Runtime.getRuntime().maxMemory() - 32L * 1024 * 1024) / 8)
            .coerceIn(5_000_000L, 48_000_000L)
        return limit?.startingSize(full, (Runtime.getRuntime().maxMemory() / 20).coerceIn(2_000_000L, 8_500_000L))
            ?: full.limited(min(16384, longest), pixelBudget)
    }

    fun filename(source: PhotoSource) = "${source.stem}-edit.${format.extension}"
}

/** Only this receipt travels through saved state. Even a full-size PNG stays on private disk. */
internal data class ReadyPhoto(
    val id: String, val original: String, val name: String, val mime: String, val size: Dimensions, val bytes: Long
) : Serializable {
    fun file(cache: File): File {
        require(UUID.fromString(id).toString() == id)
        return File(cache, "photo-export/$id")
    }

    fun release(cache: File) { file(cache).delete() }

    fun deliver(resolver: ContentResolver, cache: File, destination: Uri): PhotoCopy {
        val file = file(cache)
        if (bytes <= 0L || file.length() != bytes) {
            throw FitLimit("Android cleared the prepared copy. Tap Export to try again.")
        }
        val title = file.inputStream().use { input ->
            FitEngine.save(resolver, Uri.parse(original), destination, name, bytes) { output ->
                if (input.copyTo(output, 64 * 1024) != bytes) throw IOException("Incomplete photo copy.")
            }
        }
        return PhotoCopy(destination, title, mime, size, bytes)
    }
}

internal object PhotoFiles {
    private fun ContentResolver.stream(uri: Uri): InputStream =
        openInputStream(uri) ?: throw IOException("The photo could not be opened.")

    private fun nameOf(resolver: ContentResolver, uri: Uri, fallback: String): String = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.takeIf { it.isNotBlank() } ?: fallback
    } catch (_: Exception) {
        fallback
    }

    private fun options(sample: Int) = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        inScaled = false
    }

    private fun bounds(resolver: ContentResolver, uri: Uri): Dimensions {
        val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.stream(uri).use { BitmapFactory.decodeStream(it, null, probe) }
        if (probe.outWidth < 1 || probe.outHeight < 1) throw IOException("Unsupported or damaged photo.")
        return Dimensions(probe.outWidth, probe.outHeight)
    }

    suspend fun open(resolver: ContentResolver, uri: Uri): PhotoSource {
        val raw = bounds(resolver, uri)
        val orientation = try {
            resolver.stream(uri).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
        } catch (_: IOException) {
            1
        }
        currentCoroutineContext().ensureActive()
        val display = raw.turned(if (orientation in 5..8) 1 else 0).limited(1920, 1_920_000)
        var sample = 1
        while (raw.longest / sample > display.longest * 2 || raw.pixels / sample / sample > 5_500_000) {
            sample *= 2
        }
        val bitmap = resolver.stream(uri).use { BitmapFactory.decodeStream(it, null, options(sample)) }
            ?: throw IOException("The photo could not be decoded.")
        val preview = if (orientation == 1 && display.w == bitmap.width && display.h == bitmap.height) {
            bitmap
        } else {
            project(bitmap, orientation, Frame(), display).also { bitmap.recycle() }
        }
        val compact = display.limited(720, 388_800)
        val draft = Bitmap.createScaledBitmap(preview, compact.w, compact.h, true)
        currentCoroutineContext().ensureActive()
        return PhotoSource(uri, nameOf(resolver, uri, "Photo"), raw, orientation, preview, draft, histogram(draft))
    }

    suspend fun thumbnails(source: PhotoSource, grade: Grade): Map<Look, Bitmap> {
        val display = source.size.limited(158, 20_000)
        val small = Bitmap.createScaledBitmap(source.draft, display.w, display.h, true)
        val result = mutableMapOf<Look, Bitmap>()
        for (look in Look.entries) {
            currentCoroutineContext().ensureActive()
            val bitmap = small.copy(Bitmap.Config.ARGB_8888, true)
            process(bitmap, grade.withLook(look), null)
            result[look] = bitmap
        }
        if (small !== source.draft) small.recycle()
        return result
    }

    /** Use the same crop and colour pipeline as export, with only a small raster for the sheet. */
    suspend fun proof(source: PhotoSource, recipe: PhotoRecipe): Bitmap {
        val dimensions = recipe.frame.dimensions(source.size).limited(240)
        val result = project(source.draft, 1, recipe.frame, dimensions)
        process(result, recipe.grade, null)
        return result
    }

    suspend fun preview(source: PhotoSource, recipe: PhotoRecipe, drafting: Boolean): PhotoPreview {
        val base = if (drafting) source.draft else source.preview
        val frame = recipe.frame
        val original = if (frame == Frame()) base else {
            val target = frame.dimensions(source.size).limited(max(base.width, base.height), base.width.toLong() * base.height)
            project(base, 1, frame, target)
        }
        if (recipe.grade == Grade()) {
            return PhotoPreview(original, original, if (original === base) source.baseline else histogram(original))
        }
        val adjusted = original.copy(Bitmap.Config.ARGB_8888, true)
        val histogram = Histogram()
        process(adjusted, recipe.grade, histogram)
        return PhotoPreview(adjusted, original, histogram)
    }

    private fun project(bitmap: Bitmap, orientation: Int, frame: Frame, target: Dimensions): Bitmap {
        val matrix = projection(Dimensions(bitmap.width, bitmap.height), orientation, frame, target)
        val result = Bitmap.createBitmap(target.w, target.h, Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }

    /** One mapping for preview and export, including the four mirrored EXIF orientations. */
    internal fun projection(raw: Dimensions, orientation: Int, frame: Frame, out: Dimensions): Matrix {
        val upright = raw.turned(if (orientation in 5..8) 1 else 0).turned(frame.turns)
        val fraction = frame.safeFraction(upright)
        val w = upright.w * fraction
        val h = upright.h * fraction
        return Matrix().apply {
            setTranslate(-raw.w / 2f, -raw.h / 2f)
            when (orientation) {
                2 -> postScale(-1f, 1f)
                3 -> postRotate(180f)
                4 -> postScale(1f, -1f)
                5 -> { postRotate(90f); postScale(-1f, 1f) }
                6 -> postRotate(90f)
                7 -> { postRotate(270f); postScale(-1f, 1f) }
                8 -> postRotate(270f)
            }
            postRotate(90f * frame.turns)
            if (frame.mirror) postScale(-1f, 1f)
            postRotate(frame.angle / 10f)
            postTranslate(w * (.5f - frame.cut.left), h * (.5f - frame.cut.top))
            postScale(out.w / (w * frame.cut.width), out.h / (h * frame.cut.height))
        }
    }

    private fun histogram(bitmap: Bitmap): Histogram {
        val hist = Histogram()
        val row = IntArray(bitmap.width)
        val stride = max(1, max(bitmap.width, bitmap.height) / 480)
        for (y in 0 until bitmap.height step stride) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices step stride) hist.add(row[x])
        }
        return hist
    }

    private suspend fun process(
        bitmap: Bitmap, grade: Grade, histogram: Histogram?, progress: ((Float) -> Unit)? = null
    ) {
        if (grade == Grade() && histogram == null) return
        val w = bitmap.width
        val h = bitmap.height
        val pipeline = PhotoPipeline(grade, w, h)
        var previous = IntArray(w)
        var row = IntArray(w)
        var next = IntArray(w)
        val result = IntArray(w)
        bitmap.getPixels(row, 0, w, 0, 0, w, 1)
        row.copyInto(previous)
        val context = currentCoroutineContext()
        val stride = max(1, max(w, h) / 480)
        for (y in 0 until h) {
            if (y % 32 == 0) {
                context.ensureActive()
                progress?.invoke(y.toFloat() / h)
            }
            if (y + 1 < h) bitmap.getPixels(next, 0, w, 0, y + 1, w, 1) else row.copyInto(next)
            pipeline.row(previous, row, next, result, y)
            bitmap.setPixels(result, 0, w, 0, y, w, 1)
            if (histogram != null && y % stride == 0) {
                for (x in 0 until w step stride) histogram.add(result[x])
            }
            val swap = previous
            previous = row
            row = next
            next = swap
        }
        filmEdges(bitmap, grade)
    }

    private fun sampleFor(raw: Dimensions, frame: Frame, out: Dimensions): Int {
        val full = frame.dimensions(raw)
        var sample = 1
        while (full.longest / sample >= 2 * out.longest) sample *= 2
        return sample
    }

    @Suppress("DEPRECATION")
    private fun regionDecoder(stream: InputStream): BitmapRegionDecoder? = try {
        if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(stream)
        else BitmapRegionDecoder.newInstance(stream, false)
    } catch (_: IOException) {
        null
    }

    private suspend fun composeOriginal(
        resolver: ContentResolver, source: PhotoSource, frame: Frame, target: Dimensions,
        canvas: Canvas, progress: (Float) -> Unit
    ) {
        val toOutput = projection(source.raw, source.orientation, frame, target)
        val inverse = Matrix()
        if (!toOutput.invert(inverse)) throw IOException("The crop is too small.")
        val sample = sampleFor(source.size, frame, target)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val sourceBounds = RectF(0f, 0f, source.raw.w.toFloat(), source.raw.h.toFloat())
        val context = currentCoroutineContext()
        resolver.stream(source.uri).use { stream ->
            val decoder = regionDecoder(stream)
            if (decoder != null) try {
                val tileSize = 1024
                val step = sample * 2
                for (y in 0 until target.h step tileSize) {
                    for (x in 0 until target.w step tileSize) {
                        context.ensureActive()
                        val clip = Rect(x, y, min(x + tileSize, target.w), min(y + tileSize, target.h))
                        val bounds = RectF(clip)
                        inverse.mapRect(bounds)
                        // Overlap by two source samples to give filtering neighbouring pixels.
                        val rect = Rect(
                            max(0, floor(bounds.left / sample).toInt() * sample - step),
                            max(0, floor(bounds.top / sample).toInt() * sample - step),
                            min(source.raw.w, ceil(bounds.right / sample).toInt() * sample + step),
                            min(source.raw.h, ceil(bounds.bottom / sample).toInt() * sample + step)
                        )
                        val part = decoder.decodeRegion(rect, options(sample))
                            ?: throw IOException("The selected area could not be decoded.")
                        try {
                            canvas.save()
                            canvas.clipRect(clip)
                            canvas.concat(toOutput)
                            canvas.drawBitmap(part, null, RectF(rect), paint)
                            canvas.restore()
                        } finally {
                            part.recycle()
                        }
                    }
                    progress(min(y + tileSize, target.h).toFloat() / target.h)
                }
                return
            } finally {
                decoder.recycle()
            }
        }
        // Some phone codecs support only whole-file decoding. Refuse an unsafe allocation.
        if (source.raw.pixels / sample / sample + target.pixels > Runtime.getRuntime().maxMemory() / 6L) {
            throw IOException("This photo needs a smaller export size.")
        }
        val bitmap = resolver.stream(source.uri).use { BitmapFactory.decodeStream(it, null, options(sample)) }
            ?: throw IOException("The original could not be read.")
        try {
            canvas.concat(toOutput)
            canvas.drawBitmap(bitmap, null, sourceBounds, paint)
        } finally {
            bitmap.recycle()
        }
    }

    /** Finish rendering before Android opens the picker. The source grant can expire while it is open. */
    suspend fun prepare(
        resolver: ContentResolver, cache: File, source: PhotoSource, recipe: PhotoRecipe,
        options: ExportOptions, progress: (Float) -> Unit
    ): ReadyPhoto {
        if (bounds(resolver, source.uri) != source.raw) throw IOException("The original changed. Open it again.")
        val target = options.size(recipe.frame.dimensions(source.size))
        val context = currentCoroutineContext()
        val receipt = ReadyPhoto(UUID.randomUUID().toString(), source.uri.toString(), options.filename(source),
            options.format.mime, target, 0L)
        val temp = receipt.file(cache)
        val folder = requireNotNull(temp.parentFile)
        folder.mkdirs()
        val expired = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        folder.listFiles()?.filter { it.lastModified() < expired }?.forEach { it.delete() }
        try {
            val result = Bitmap.createBitmap(target.w, target.h, Bitmap.Config.ARGB_8888)
            val limit = options.limit
            var size = target
            try {
                val canvas = Canvas(result)
                composeOriginal(resolver, source, recipe.frame, target, canvas) { progress(.32f * it) }
                process(result, recipe.grade, null) { progress(.32f + .5f * it) }
                context.ensureActive()
                if (options.format == PhotoFormat.Jpeg) {
                    // Apply the matte after grading so transparent areas stay white.
                    canvas.drawColor(android.graphics.Color.WHITE, PorterDuff.Mode.DST_OVER)
                }
                progress(.84f)
                if (limit != null) {
                    val found = FitEngine.measuredJpeg(limit, target, result) { dimensions ->
                        Bitmap.createScaledBitmap(result, dimensions.w, dimensions.h, true)
                    }
                    size = found.size
                    temp.writeBytes(found.data)
                    if (temp.length() != found.data.size.toLong()) throw IOException("Incomplete JPEG.")
                } else {
                    temp.outputStream().buffered().use { out ->
                        if (!result.compress(options.format.codec, options.quality, out)) {
                            throw IOException("The image could not be encoded.")
                        }
                    }
                }
            } finally {
                result.recycle()
            }
            context.ensureActive()
            val bytes = temp.length()
            if (bytes <= 0L || (limit != null && bytes > limit.maxBytes)) throw IOException("Invalid photo size.")
            progress(.96f)
            return receipt.copy(size = size, bytes = bytes)
        } catch (failure: Throwable) {
            temp.delete()
            throw failure
        }
    }

    suspend fun export(
        resolver: ContentResolver, cache: File, source: PhotoSource, recipe: PhotoRecipe,
        options: ExportOptions, destination: Uri, progress: (Float) -> Unit
    ): PhotoCopy {
        if (source.uri == destination) throw IOException("Choose a different file to keep the original.")
        val ready = prepare(resolver, cache, source, recipe, options, progress)
        try {
            currentCoroutineContext().ensureActive()
            return ready.deliver(resolver, cache, destination).also { progress(1f) }
        } finally {
            ready.release(cache)
        }
    }
}
