package dev.dheeraj.pocket.extras

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Size
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import dev.dheeraj.pocket.fit.TrialBuffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal sealed interface SizeRule {
    data class Quality(val percent: Int) : SizeRule
    /** Exclusive, including metadata in the final output. */
    data class Under(val bytes: Long) : SizeRule { init { require(bytes in 2..Int.MAX_VALUE.toLong()) } }
}

internal sealed interface Resize {
    data object Original : Resize
    data class LongEdge(val pixels: Int) : Resize
    /** Keep every edge on a white canvas unless the user explicitly wants the crop. */
    data class Exact(val width: Int, val height: Int, val crop: Boolean = false) : Resize
}

internal data class PhotoOptions(
    val rule: SizeRule,
    val resize: Resize,
    /** Null keeps the original format, or JPG when that format can't be written. */
    val format: PhotoFormat?,
    val keepDetails: Boolean,
)

internal class PhotoResult(val format: PhotoFormat, val width: Int, val height: Int, val bytes: Long)

internal class PhotoDetail(val label: String, val value: String)

/** Decodes, shapes and encodes photos on the device. One photo is in memory at a time. */
internal object PhotoEngine {

    /** The most pixels one photo may take while it is open. Editing needs up to two copies of it. */
    fun pixelBudget(context: Context): Long {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (manager.isLowRamDevice) return 8_000_000
        val free = ActivityManager.MemoryInfo().also(manager::getMemoryInfo).availMem
        return (free / 4 / (4 * 2)).coerceIn(12_000_000, 50_000_000)
    }

    fun formatOf(file: File): PhotoFormat? =
        file.inputStream().use { input -> PhotoFormat.of(ByteArray(12).let { it.copyOf(maxOf(0, input.read(it))) }) }

    /** Size as displayed, after rotation. */
    fun size(file: File): Size? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val turned = formatOf(file) != null && orientation(file) in 5..8
        return if (turned) Size(options.outHeight, options.outWidth) else Size(options.outWidth, options.outHeight)
    }

    fun preview(file: File, edge: Int): Bitmap? = try {
        decode(file, 12_000_000) { size -> fitted(size, edge) }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    fun process(source: File, options: PhotoOptions, target: File, budget: Long, check: () -> Unit): PhotoResult {
        val original = formatOf(source)
        val format = options.format ?: original ?: PhotoFormat.Jpeg
        val size = size(source) ?: throw unreadable()
        val sameShape = when (val resize = options.resize) {
            Resize.Original -> true
            is Resize.LongEdge -> max(size.width, size.height) <= resize.pixels
            is Resize.Exact -> size.width == resize.width && size.height == resize.height
        }
        val untouched = original == format && sameShape
        if (untouched && options.rule is SizeRule.Under) {
            // Already small enough. Encoding it again could only lose detail.
            copy(source, format, target, options.keepDetails)
            if (target.length() in 1 until options.rule.bytes) return PhotoResult(format, size.width, size.height, target.length())
        }
        check()

        // Decode towards the file budget. A 50 MP source should not allocate a full-size raster
        // and run the encoder twice at that size just to create a 50 KB copy.
        val targetPixels = if (options.rule is SizeRule.Under && options.resize == Resize.Original)
            minOf(budget, (options.rule.bytes * 36).coerceAtLeast(500_000L)) else budget
        val bitmap = shaped(source, options.resize, targetPixels)
        val encoded = try {
            check()
            when (val rule = options.rule) {
                is SizeRule.Quality -> Encoded(encode(bitmap, format, rule.percent), bitmap.width, bitmap.height)
                is SizeRule.Under -> {
                    // EXIF is inserted by the platform after encoding. Measure the actual overhead
                    // and re-encode from the original raster when it consumes our remaining space.
                    var allowance = rule.bytes - 1
                    repeat(4) {
                        if (allowance < 1) throw ToolException("The photo details alone are too large. Turn on Remove details.")
                        val trial = underLimit(bitmap, format, allowance, options.resize is Resize.Exact, check)
                        target.writeBytes(trial.bytes)
                        if (options.keepDetails) copyDetails(source, target)
                        check()
                        val final = target.length()
                        if (final in 1 until rule.bytes) return PhotoResult(format, trial.width, trial.height, final)
                        val addedBytes = (final - trial.bytes.size).coerceAtLeast(0L)
                        // JPEG quality has discrete steps. Subtract the full measured overhead
                        // from the cap, even when the encoder undershot its previous allowance.
                        allowance = minOf(allowance - 1L, rule.bytes - 1L - addedBytes)
                    }
                    throw ToolException("This photo needs a larger limit. Try removing its details.")
                }
            }
        } finally {
            bitmap.recycle()
        }
        if (untouched && encoded.bytes.size >= source.length()) {
            copy(source, format, target, options.keepDetails)
            return PhotoResult(format, size.width, size.height, target.length())
        }
        target.writeBytes(encoded.bytes)
        if (options.keepDetails) copyDetails(source, target)
        return PhotoResult(format, encoded.width, encoded.height, target.length())
    }

    private class Encoded(val bytes: ByteArray, val width: Int, val height: Int)

    private fun underLimit(bitmap: Bitmap, format: PhotoFormat, limit: Long, fixedShape: Boolean, check: () -> Unit): Encoded {
        var scaled = bitmap
        var scaledBy = 1.0
        val found = try {
            SizeFit.find(
                target = limit,
                lossy = format != PhotoFormat.Png,
                // A form that asks for exact pixels gets them, at whatever quality that takes.
                floor = if (fixedShape) 5 else 45,
                smallestScale = if (fixedShape) 1.0 else 0.5 / max(bitmap.width, bitmap.height),
            ) { quality, scale ->
                check()
                if (scale != scaledBy) {
                    val width = max(1, (bitmap.width * scale).roundToInt())
                    val height = max(1, (bitmap.height * scale).roundToInt())
                    if (scaled !== bitmap) scaled.recycle()
                    scaled = bitmap.shrunkTo(width, height)
                    scaledBy = scale
                }
                val out = TrialBuffer(limit.toInt())
                writeEncoded(scaled, format, quality, out)
                val result = out.finish()
                val candidate = result.data?.let { Encoded(it, scaled.width, scaled.height) }
                SizeFit.Attempt(candidate, result.count)
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        return found ?: throw ToolException(
            if (fixedShape) "This photo can't be that small at these exact dimensions. Raise the limit or use fewer pixels."
            else "This photo can't be made that small. Raise the limit" + if (format == PhotoFormat.Png) " or choose JPG." else ".",
        )
    }

    private fun shaped(source: File, resize: Resize, budget: Long): Bitmap = when (resize) {
        Resize.Original -> decode(source, budget) { it }
        is Resize.LongEdge -> decode(source, budget) { fitted(it, resize.pixels) }
        is Resize.Exact -> if (!resize.crop) fitInside(source, resize, budget) else {
            val cover = decode(source, budget) { size ->
                val scale = max(resize.width / size.width.toDouble(), resize.height / size.height.toDouble())
                if (scale >= 1) size
                else Size(
                    max(resize.width, (size.width * scale).roundToInt()),
                    max(resize.height, (size.height * scale).roundToInt()),
                )
            }
            val scale = max(resize.width / cover.width.toDouble(), resize.height / cover.height.toDouble())
            val w = (resize.width / scale).coerceAtMost(cover.width.toDouble())
            val h = (resize.height / scale).coerceAtMost(cover.height.toDouble())
            val left = ((cover.width - w) / 2).roundToInt()
            val top = ((cover.height - h) / 2).roundToInt()
            val result = Bitmap.createBitmap(resize.width, resize.height, Bitmap.Config.ARGB_8888)
            Canvas(result).drawBitmap(
                cover,
                Rect(left, top, left + w.roundToInt(), top + h.roundToInt()),
                RectF(0f, 0f, resize.width.toFloat(), resize.height.toFloat()),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            cover.recycle()
            result
        }
    }

    private fun fitInside(source: File, target: Resize.Exact, budget: Long): Bitmap {
        val image = decode(source, budget) { size ->
            val scale = minOf(1.0, target.width.toDouble() / size.width, target.height.toDouble() / size.height)
            Size(max(1, (size.width * scale).roundToInt()), max(1, (size.height * scale).roundToInt()))
        }
        try {
            val scale = minOf(target.width.toFloat() / image.width, target.height.toFloat() / image.height)
            val x = (target.width - image.width * scale) / 2f
            val y = (target.height - image.height * scale) / 2f
            val result = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
            with(Canvas(result)) {
                drawColor(Color.WHITE)
                drawBitmap(image, null, RectF(x, y, target.width - x, target.height - y), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return result
        } finally {
            image.recycle()
        }
    }

    private fun fitted(size: Size, edge: Int): Size {
        val scale = edge / max(size.width, size.height).toDouble()
        if (scale >= 1) return size
        return Size(max(1, (size.width * scale).roundToInt()), max(1, (size.height * scale).roundToInt()))
    }

    private fun within(size: Size, budget: Long): Size {
        val pixels = size.width.toLong() * size.height
        if (pixels <= budget) return size
        val scale = sqrt(budget / pixels.toDouble())
        return Size(max(1, (size.width * scale).toInt()), max(1, (size.height * scale).toInt()))
    }

    /** Opens a photo upright and in sRGB. [shape] receives the displayed size and returns the size wanted. */
    internal fun decode(file: File, budget: Long, shape: (Size) -> Size): Bitmap = try {
        if (Build.VERSION.SDK_INT >= 28) decodeModern(file, budget, shape) else decodeLegacy(file, budget, shape)
    } catch (failure: IOException) {
        throw unreadable(failure)
    }

    @RequiresApi(28)
    private fun decodeModern(file: File, budget: Long, shape: (Size) -> Size): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val target = within(shape(info.size), budget)
            if (target != info.size) decoder.setTargetSize(target.width, target.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }

    private fun decodeLegacy(file: File, budget: Long, shape: (Size) -> Size): Bitmap {
        val full = size(file) ?: throw unreadable()
        val target = within(shape(full), budget)
        val options = BitmapFactory.Options()
        options.inSampleSize = 1
        while (full.width / (options.inSampleSize * 2) >= target.width && full.height / (options.inSampleSize * 2) >= target.height) {
            options.inSampleSize *= 2
        }
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: throw unreadable()
        val turn = Matrix().apply {
            when (orientation(file)) {
                2 -> setScale(-1f, 1f)
                3 -> setRotate(180f)
                4 -> setScale(1f, -1f)
                5 -> { setRotate(90f); postScale(-1f, 1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(-90f); postScale(-1f, 1f) }
                8 -> setRotate(-90f)
            }
        }
        val upright = if (turn.isIdentity) decoded
        else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, turn, true)
        return upright.shrunkTo(target.width, target.height)
    }

    private fun encode(bitmap: Bitmap, format: PhotoFormat, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeEncoded(bitmap, format, quality, out)
        return out.toByteArray()
    }

    private fun writeEncoded(bitmap: Bitmap, format: PhotoFormat, quality: Int, out: OutputStream) {
        val done = when (format) {
            PhotoFormat.Jpeg -> {
                val rgb = flat(bitmap)
                try { rgb.compress(Bitmap.CompressFormat.JPEG, quality, out) }
                finally { if (rgb !== bitmap) rgb.recycle() }
            }
            PhotoFormat.Png -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            PhotoFormat.WebP -> {
                @Suppress("DEPRECATION")
                val webp = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
                // The older format switches to lossless at exactly 100.
                bitmap.compress(webp, minOf(quality, 99), out)
            }
        }
        if (!done) throw IOException("encoder failed")
    }

    /** JPG has no transparency. White is what people expect behind it. */
    private fun flat(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(result).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        return result
    }

    // Details

    private fun orientation(file: File): Int = try {
        ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1).takeIf { it in 1..8 } ?: 1
    } catch (_: IOException) {
        1
    }

    private fun copy(source: File, format: PhotoFormat, target: File, keepDetails: Boolean) {
        if (keepDetails) source.copyTo(target, overwrite = true) else stripTo(source, format, target)
    }

    private fun stripTo(source: File, format: PhotoFormat, target: File) {
        source.inputStream().buffered(64 * 1024).use { input ->
            target.outputStream().buffered(64 * 1024).use { MetadataCleaner.clean(format, input, it, orientation(source)) }
        }
    }

    /** Removes details without touching pixels when the format allows. HEIC and others become a high quality JPG. */
    fun clean(source: File, target: File, budget: Long): PhotoFormat {
        val format = formatOf(source)
        if (format != null) {
            stripTo(source, format, target)
            return format
        }
        val bitmap = decode(source, budget) { it }
        target.writeBytes(encode(bitmap, PhotoFormat.Jpeg, 95))
        bitmap.recycle()
        return PhotoFormat.Jpeg
    }

    fun details(file: File): List<PhotoDetail> {
        val exif = try { ExifInterface(file) } catch (_: IOException) { return emptyList() }
        fun text(vararg tags: String) = tags.firstNotNullOfOrNull { tag ->
            exif.getAttribute(tag)?.trim { it <= ' ' }?.takeIf(String::isNotEmpty)
        }
        return buildList {
            exif.latLong?.let { (lat, long) -> add(PhotoDetail("Location", "%.4f, %.4f".format(Locale.ROOT, lat, long))) }
            val make = text(ExifInterface.TAG_MAKE)
            val model = text(ExifInterface.TAG_MODEL)
            val camera = if (make != null && model?.startsWith(make, ignoreCase = true) == false) "$make $model" else model ?: make
            camera?.let { add(PhotoDetail("Camera", it)) }
            text(ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME)?.let { add(PhotoDetail("Taken", date(it))) }
            text(ExifInterface.TAG_BODY_SERIAL_NUMBER, ExifInterface.TAG_LENS_SERIAL_NUMBER)
                ?.let { add(PhotoDetail("Serial number", it)) }
            text(ExifInterface.TAG_ARTIST, ExifInterface.TAG_CAMERA_OWNER_NAME)?.let { add(PhotoDetail("Author", it)) }
            text(ExifInterface.TAG_COPYRIGHT)?.let { add(PhotoDetail("Copyright", it)) }
            text(ExifInterface.TAG_IMAGE_DESCRIPTION)?.let { add(PhotoDetail("Description", it)) }
            text(ExifInterface.TAG_SOFTWARE)?.let { add(PhotoDetail("Software", it)) }
            if (exif.hasThumbnail()) add(PhotoDetail("Hidden preview", "Small copy of the photo"))
            if (exif.getAttributeBytes(ExifInterface.TAG_XMP) != null) add(PhotoDetail("Editing data", "XMP"))
        }
    }

    /** "2026:12:24 18:05:11" to "2026-12-24 18:05". */
    private fun date(value: String): String {
        val match = Regex("(\\d{4}):(\\d{2}):(\\d{2}) (\\d{2}:\\d{2}).*").matchEntire(value) ?: return value
        val (year, month, day, time) = match.destructured
        return "$year-$month-$day $time"
    }

    private fun copyDetails(source: File, target: File) {
        try {
            val from = ExifInterface(source)
            val to = ExifInterface(target)
            for (tag in KEPT_TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.saveAttributes()
        } catch (failure: IOException) {
            throw ToolException("The photo details couldn't be copied. Turn on Remove details and try again.", failure)
        }
    }

    // Photos for a PDF

    /** Prepares a JPEG page. An ordinary JPEG goes in unchanged, so nothing is lost and little memory is used. */
    fun page(source: File, target: File, compact: Boolean, budget: Long): PhotoPage {
        if (!compact && formatOf(source) == PhotoFormat.Jpeg) {
            val info = source.inputStream().buffered().use(JpegInfo::read)
            val rotation = when (orientation(source)) { 1 -> 0; 3 -> 180; 6 -> 90; 8 -> 270; else -> null }
            if (info != null && info.bits == 8 && (info.components == 1 || info.components == 3) && rotation != null) {
                stripTo(source, PhotoFormat.Jpeg, target)
                return PhotoPage(target, info.width, info.height, info.components, rotation)
            }
        }
        val bitmap = decode(source, budget) { fitted(it, if (compact) 1754 else 3508) }
        target.writeBytes(encode(bitmap, PhotoFormat.Jpeg, if (compact) 75 else 92))
        return PhotoPage(target, bitmap.width, bitmap.height, 3, 0).also { bitmap.recycle() }
    }

    /** Looks for codes at a few sizes, because small ones need detail and noisy ones need smoothing. */
    fun readCodes(file: File, check: () -> Unit): List<FoundCode> {
        for (edge in listOf(1400, 2800, 700)) {
            check()
            val bitmap = flat(decode(file, 12_000_000) { fitted(it, edge) })
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val width = bitmap.width
            val height = bitmap.height
            bitmap.recycle()
            val found = QrReader.read(pixels, width, height, check)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun unreadable(cause: Throwable? = null) =
        ToolException("Pocket can't read this photo. It may be damaged or in a format this phone doesn't support.", cause)

    private val KEPT_TAGS = listOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
    )
}
