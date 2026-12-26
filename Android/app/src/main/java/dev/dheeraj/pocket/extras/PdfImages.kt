package dev.dheeraj.pocket.extras

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A PDF ready to work on. [file] is always readable without a password. */
internal class PdfSource(
    val name: String,
    val file: File,
    val size: Long,
    val pageCount: Int,
    val wasLocked: Boolean,
) : Closeable {
    val previews = PagePreviews(file)

    override fun close() {
        previews.close()
        file.delete()
    }
}

/** Draws page thumbnails one at a time and keeps recent ones. */
internal class PagePreviews(private val file: File) : Closeable {
    private var renderer: PdfRenderer? = null
    private var closed = false
    private val cache = object : LruCache<Pair<Int, Int>, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Pair<Int, Int>, value: Bitmap) = value.byteCount
    }

    fun cached(index: Int, width: Int): Bitmap? = cache.get(index to width)

    /** Returns null when Android's renderer can't draw the page. The page can still be copied. */
    suspend fun page(index: Int, width: Int): Bitmap? =
        cached(index, width) ?: withContext(Dispatchers.IO) { draw(index, width) }

    @Synchronized
    private fun draw(index: Int, width: Int): Bitmap? {
        if (closed) return null
        cached(index, width)?.let { return it }
        return try {
            val active = renderer ?: open(file).also { renderer = it }
            active.openPage(index).use { page ->
                val height = (width.toLong() * page.height / max(1, page.width)).coerceIn(1, width * 4L).toInt()
                blank(width, height).also {
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    cache.put(index to width, it)
                }
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /** Waits for a page in progress on another thread, so the screen never stalls. */
    override fun close() {
        thread(name = "pdf-previews-close") {
            synchronized(this) {
                closed = true
                runCatching { renderer?.close() }
                renderer = null
                cache.evictAll()
            }
        }
    }

    companion object {
        fun open(file: File): PdfRenderer {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return try {
                PdfRenderer(descriptor)
            } catch (failure: Throwable) {
                descriptor.close()
                throw ToolException("Android couldn't draw this PDF.", failure)
            }
        }

        fun blank(width: Int, height: Int): Bitmap =
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    }
}

internal object PdfImages {
    class Exported(val width: Int, val height: Int, val reduced: Boolean)

    /** Draws one page into [target]. Very large pages are drawn smaller so they fit in [maxPixels]. */
    fun export(renderer: PdfRenderer, index: Int, dpi: Int, format: PhotoFormat, maxPixels: Long, target: File): Exported =
        renderer.openPage(index).use { page ->
            val wanted = dpi / 72.0
            val pixels = page.width * wanted * page.height * wanted
            val scale = if (pixels > maxPixels) wanted * sqrt(maxPixels / pixels) else wanted
            val width = max(1, (page.width * scale).roundToInt())
            val height = max(1, (page.height * scale).roundToInt())
            val bitmap = PagePreviews.blank(width, height)
            try {
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                target.outputStream().use {
                    val done = if (format == PhotoFormat.Png) bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    else bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
                    if (!done) throw IOException("encoder failed")
                }
            } finally {
                bitmap.recycle()
            }
            Exported(width, height, scale < wanted)
        }
}

/** How hard to squeeze the pictures in a PDF. [edge] is the longest side kept, in pixels. */
internal enum class PdfLevel(val label: String, val edge: Int, val quality: Int) {
    Light("Light", 2480, 82),
    Balanced("Balanced", 1754, 72),
    Small("Small", 1240, 60),
    Smaller("", 900, 50),
    Smallest("", 640, 40),
}

/** Shrinks a PDF by re-encoding its photos. Text, fonts, links and line art are copied as they are. */
internal class PdfShrinker(private val source: PdfFile, private val level: PdfLevel) {
    private val masks = HashSet<Int>()

    fun write(target: File, steps: Steps) = PdfOps.rewrite(source, target, null, steps, ::recode)

    private fun recode(stream: PdfStream): Replacement? {
        val dict = stream.dict
        if (name(dict["Subtype"]) != "Image") return null
        for (key in listOf("SMask", "Mask")) (dict[key] as? PdfRef)?.let { masks += it.number }
        if (stream.owner.number in masks || stream.length < SKIP_BELOW) return null
        if (dict["Decode"] != null || (source.resolve(dict["ImageMask"]) as? PdfBool)?.value == true) return null
        if (source.resolve(dict["Mask"]) is PdfArray) return null
        // A matte is tied to the exact pixels of its picture.
        if ((source.resolve(dict["SMask"]) as? PdfStream)?.dict?.get("Matte") != null) return null

        val width = (source.resolve(dict["Width"]) as? PdfNumber)?.int ?: return null
        val height = (source.resolve(dict["Height"]) as? PdfNumber)?.int ?: return null
        val components = components(dict["ColorSpace"]) ?: return null
        val filters = source.filters(dict)
        return try {
            if (!WRAPPERS.containsAll(filters.dropLast(1))) return null
            val bitmap = when (filters.lastOrNull()) {
                "DCTDecode" -> if (source.decodeParams(dict, filters.lastIndex) != null) null else jpeg(stream, components)
                "FlateDecode" -> raw(stream, width, height, components)
                else -> null
            } ?: return null
            encode(bitmap, dict, components, stream.length, filters.last() == "FlateDecode")
        } catch (_: ToolException) {
            null // An odd picture stays as it was.
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun jpeg(stream: PdfStream, components: Int): Bitmap? {
        if (stream.length > MAX_STORED) return null
        val bytes = source.decode(stream, MAX_STORED, until = "DCTDecode")
        val info = JpegInfo.read(bytes.inputStream()) ?: return null
        if (info.components != components || info.bits != 8) return null
        val options = BitmapFactory.Options()
        while (max(info.width, info.height) / (options.inSampleSize.coerceAtLeast(1) * 2) >= level.edge) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun raw(stream: PdfStream, width: Int, height: Int, components: Int): Bitmap? {
        if ((source.resolve(stream.dict["BitsPerComponent"]) as? PdfNumber)?.int != 8) return null
        val expected = width.toLong() * height * components
        if (width < 1 || height < 1 || expected > MAX_RAW) return null
        val bytes = source.decode(stream, (expected + height + 1024).toInt())
        if (bytes.size < expected) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        var at = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = bytes[at++].toInt() and 0xFF
                val g = if (components == 3) bytes[at++].toInt() and 0xFF else r
                val b = if (components == 3) bytes[at++].toInt() and 0xFF else r
                row[x] = Color.rgb(r, g, b)
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        return bitmap
    }

    private fun encode(bitmap: Bitmap, dict: PdfDict, components: Int, stored: Long, wasLossless: Boolean): Replacement? {
        val edge = max(bitmap.width, bitmap.height)
        val scaled = if (edge <= level.edge) bitmap
        else bitmap.shrunkTo(bitmap.width * level.edge / edge, bitmap.height * level.edge / edge)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, level.quality, out)
        // Trading a lossless picture for a lossy one needs a clear gain.
        if (out.size() > stored * (if (wasLossless) 0.7 else 0.9)) return null
        val entries = LinkedHashMap((dict - setOf("Length", "Filter", "DecodeParms")).entries)
        entries["Width"] = PdfNumber(scaled.width)
        entries["Height"] = PdfNumber(scaled.height)
        entries["BitsPerComponent"] = PdfNumber(8)
        entries["Filter"] = PdfName("DCTDecode")
        // Android always writes colour JPEGs.
        if (components == 1) entries["ColorSpace"] = PdfName("DeviceRGB")
        return Replacement(PdfDict(entries), out.toByteArray())
    }

    /** 1 for grey, 3 for RGB, null for anything a phone can't re-encode faithfully. */
    private fun components(space: PdfObject?): Int? = when (val value = source.resolve(space)) {
        is PdfName -> when (value.value) { "DeviceRGB" -> 3; "DeviceGray" -> 1; else -> null }
        is PdfArray -> when (name(value.items.firstOrNull())) {
            "CalRGB" -> 3
            "CalGray" -> 1
            "ICCBased" -> ((source.resolve(value.items.getOrNull(1)) as? PdfStream)?.dict?.int("N"))
                ?.takeIf { it == 1 || it == 3 }
            else -> null
        }
        else -> null
    }

    private fun name(value: PdfObject?) = (source.resolve(value) as? PdfName)?.value

    private companion object {
        val WRAPPERS = setOf("ASCII85Decode", "ASCIIHexDecode", "FlateDecode")
        const val SKIP_BELOW = 6 * 1024
        const val MAX_STORED = 48 * 1024 * 1024
        const val MAX_RAW = 48L * 1024 * 1024
    }
}

/** Halves repeatedly before the last step. One large step would skip pixels and look rough. */
internal fun Bitmap.shrunkTo(width: Int, height: Int): Bitmap {
    val w = max(1, width)
    val h = max(1, height)
    var current = this
    while (current.width / 2 >= w && current.height / 2 >= h && current.width >= 4 && current.height >= 4) {
        current = Bitmap.createScaledBitmap(current, current.width / 2, current.height / 2, true)
    }
    return if (current.width == w && current.height == h) current else Bitmap.createScaledBitmap(current, w, h, true)
}
