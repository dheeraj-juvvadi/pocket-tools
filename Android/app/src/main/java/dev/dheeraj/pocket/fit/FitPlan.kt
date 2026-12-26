package dev.dheeraj.pocket.fit

import dev.dheeraj.pocket.photo.Dimensions
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal const val MAX_KB = 10_000
internal const val MAX_SET_KB = 100_000
internal const val MAX_EDGE = 8_192
internal const val MAX_PIXELS = 12_000_000L

internal enum class Framing { Crop, Fit }

internal data class FitDraft(
    val limit: String = "100",
    val mb: Boolean = false,
    val exact: Boolean = false,
    val width: String = "",
    val height: String = "",
    val framing: Framing = Framing.Fit,
    val x: Float = .5f,
    val y: Float = .5f,
    val maxKB: Int = MAX_KB
) {
    private fun number(input: String, maximum: Int): Int? =
        input.takeIf { text -> text.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..maximum }

    val kb: Int? get() {
        if (!mb) return number(limit, maxKB)
        val decimal = limit.replace(',', '.')
        if (decimal.length > 7 || !decimal.matches(Regex("[0-9]{0,3}([.][0-9]{0,3})?"))) return null
        return decimal.toBigDecimalOrNull()?.movePointRight(3)?.toInt()?.takeIf { it in 1..maxKB }
    }

    fun switchUnit(next: Boolean): FitDraft {
        if (mb == next) return this
        val cap = kb
        return copy(mb = next, limit = when {
            cap == null -> ""
            next -> cap.toBigDecimal().movePointLeft(3).stripTrailingZeros().toPlainString()
            else -> cap.toString()
        })
    }

    val capLabel get() = limit + if (mb) " MB" else " KB"

    val w get() = number(width, MAX_EDGE)
    val h get() = number(height, MAX_EDGE)
    val problem: String? get() = when {
        kb == null && mb -> "Enter 0.001 to ${maxKB / 1_000} MB, using up to three decimal places."
        kb == null -> "Enter a whole number from 1 to ${String.format(Locale.US, "%,d", maxKB)} KB."
        !exact -> null
        w == null || h == null -> "Enter a width and height from 1 to 8,192 pixels."
        w!!.toLong() * h!! > MAX_PIXELS -> "Use 12 megapixels or less."
        else -> null
    }

    fun spec(): FitSpec? {
        if (problem != null || (kb ?: 0) > MAX_KB) return null
        return FitSpec(kb!!, if (exact) Dimensions(w!!, h!!) else null, framing, x, y)
    }
}

internal data class FitSpec(
    val kb: Int,
    val fixed: Dimensions? = null,
    val framing: Framing = Framing.Fit,
    val x: Float = .5f,
    val y: Float = .5f
) {
    init {
        require(kb in 1..MAX_KB && x in 0f..1f && y in 0f..1f)
        require(fixed == null || (fixed.longest <= MAX_EDGE && fixed.pixels <= MAX_PIXELS))
    }

    // Some upload forms reject equality and use decimal KB even when a phone shows KiB.
    val maxBytes get() = kb * 1_000 - 1
    val crop get() = fixed != null && framing == Framing.Crop

    fun startingSize(source: Dimensions, budget: Long): Dimensions {
        fixed?.let { return it }
        // A phone screenshot or low-noise photo can retain its full dimensions at low byte rates.
        // Leave the final decision to a real trial before resampling.
        val pixels = (maxBytes.toLong() * 36).coerceIn(500_000L, budget.coerceAtLeast(500_000L))
        return source.limited(MAX_EDGE, pixels)
    }
}

/** The same placement drives the finger-following preview and the final JPEG. */
internal data class Placement(val left: Float, val top: Float, val width: Float, val height: Float)

internal fun placement(source: Dimensions, output: Dimensions, spec: FitSpec): Placement {
    val fitted = output.w.toFloat() / source.w
    val tall = output.h.toFloat() / source.h
    val scale = if (spec.crop) max(fitted, tall) else min(fitted, tall)
    val width = source.w * scale
    val height = source.h * scale
    return Placement(
        (output.w - width) * if (spec.crop) spec.x else .5f,
        (output.h - height) * if (spec.crop) spec.y else .5f,
        width, height
    )
}

internal class FitLimit(message: String) : Exception(message)

internal data class FitBytes(val data: ByteArray, val size: Dimensions, val quality: Int)
internal data class Compression(val count: Long, val data: ByteArray?)

/** A trial may be far larger than the target. Count it exactly without keeping the excess in RAM. */
internal class TrialBuffer(private val maximum: Int) : OutputStream() {
    private val buffer = ByteArrayOutputStream(min(65_536, maximum))
    private var count = 0L

    override fun write(b: Int) {
        count++
        if (count <= maximum) buffer.write(b)
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        count += len
        if (count <= maximum) buffer.write(bytes, off, len)
    }

    fun finish() = Compression(count, if (count in 1L..maximum.toLong()) buffer.toByteArray() else null)
}

internal object FitSearch {
    /**
     * Keep a useful JPEG quality when pixels can change. For fixed geometry only the encoder may
     * vary. Save a successful trial itself, so a different encoder run cannot miss the cap.
     */
    fun find(
        spec: FitSpec, start: Dimensions,
        trial: (size: Dimensions, quality: Int) -> Compression
    ): FitBytes {
        require(spec.fixed == null || spec.fixed == start)
        val fixed = spec.fixed != null
        val minimum = if (fixed) 1 else 58
        var dimensions = start
        while (true) {
            var best: FitBytes? = null
            fun attempt(quality: Int): Long {
                val encoded = trial(dimensions, quality)
                val data = encoded.data
                if (data != null && data.size.toLong() == encoded.count && data.size in 1..spec.maxBytes) {
                    if (quality > (best?.quality ?: 0)) best = FitBytes(data, dimensions, quality)
                }
                return encoded.count
            }

            val at80 = attempt(80)
            var low = 81
            var high = 96
            if (best == null) {
                val smallest = attempt(minimum)
                if (best == null) {
                    if (fixed) throw FitLimit(
                        "This photo won’t fit under ${spec.kb} KB at ${dimensions.label} px. Raise the limit or reduce the pixels."
                    )
                    if (dimensions.longest == 1) throw FitLimit("This limit is too small for a JPEG.")
                    // Area roughly follows bytes. Scale down from the source aspect every time.
                    val factor = (.93 * sqrt(spec.maxBytes.toDouble() / max(1L, smallest))).coerceIn(.1, .88)
                    val nextEdge = max(1, (dimensions.longest * factor).toInt())
                    dimensions = start.limited(min(nextEdge, dimensions.longest - 1))
                    continue
                }
                low = minimum + 1
                high = 79
            } else if (at80 < spec.maxBytes * .50) {
                attempt(96)
                if (best.quality == 96) return best
                high = 95
            }
            while (low <= high) {
                val middle = (low + high) / 2
                attempt(middle)
                if (best.quality >= middle) low = middle + 1 else high = middle - 1
            }
            return requireNotNull(best)
        }
    }
}

internal fun displayBytes(bytes: Long): String = when {
    bytes < 1000 -> "$bytes B"
    bytes >= 1_000_000 -> String.format(Locale.US, "%.2f MB", (bytes / 10_000) / 100.0)
    // Truncate rather than showing 100 KB for a file with 99,999 bytes.
    else -> String.format(Locale.US, "%.2f KB", (bytes / 10) / 100.0)
}

internal fun exactBytes(bytes: Long) = String.format(Locale.US, "%,d bytes", bytes)
