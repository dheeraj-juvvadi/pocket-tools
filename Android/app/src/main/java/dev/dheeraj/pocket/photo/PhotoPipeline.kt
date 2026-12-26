package dev.dheeraj.pocket.photo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

internal fun luminance(argb: Int): Int =
    ((argb ushr 16 and 255) * 54 + (argb ushr 8 and 255) * 183 + (argb and 255) * 19 + 128) ushr 8

internal class Histogram {
    val red = IntArray(256)
    val green = IntArray(256)
    val blue = IntArray(256)
    val luma = IntArray(256)

    fun add(argb: Int) {
        if ((argb ushr 24) == 0) return
        red[argb ushr 16 and 255]++
        green[argb ushr 8 and 255]++
        blue[argb and 255]++
        luma[luminance(argb)]++
    }
}

/** Cubic Hermite interpolation. Horizontal tangents at local extrema prevent overshoot. */
internal fun curveLut(points: List<Int>): FloatArray {
    require(points.size == linearCurve.size)
    val slopes = FloatArray(4) { i ->
        (points[i + 1] - points[i]).toFloat() / (linearCurve[i + 1] - linearCurve[i])
    }
    val tangent = FloatArray(5) { i ->
        when {
            i == 0 -> slopes.first()
            i == 4 -> slopes.last()
            slopes[i - 1] * slopes[i] <= 0 -> 0f
            else -> 2f * slopes[i - 1] * slopes[i] / (slopes[i - 1] + slopes[i])
        }
    }
    return FloatArray(256) { value ->
        val i = min(3, value / 64)
        val length = linearCurve[i + 1] - linearCurve[i]
        val t = (value - linearCurve[i]).toFloat() / length
        val tt = t * t
        val ttt = tt * t
        ((2 * ttt - 3 * tt + 1) * points[i] + (ttt - 2 * tt + t) * length * tangent[i] +
            (-2 * ttt + 3 * tt) * points[i + 1] + (ttt - tt) * length * tangent[i + 1])
            .coerceIn(0f, 255f)
    }
}

private val toLinear = DoubleArray(256) { value ->
    val v = value / 255.0
    if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
}

private fun channel(multiplier: Double) = FloatArray(256) { value ->
    val linear = toLinear[value] * multiplier
    val s = if (linear <= .0031308) 12.92 * linear else 1.055 * linear.pow(1.0 / 2.4) - .055
    (s * 255).toFloat()
}

/** Costly tone functions run once per adjustment. Per-pixel work uses small lookup tables. */
internal class PhotoPipeline(private val grade: Grade, width: Int, private val height: Int) {
    private val exposure = 2.0.pow(grade.effective(Adjustment.Exposure).toDouble())
    private val warmth = grade.effective(Adjustment.Warmth)
    private val tint = grade.effective(Adjustment.Tint)
    private val red = channel(exposure * 2.0.pow(.54 * warmth + .22 * tint))
    private val green = channel(exposure * 2.0.pow(-.34 * tint))
    private val blue = channel(exposure * 2.0.pow(-.65 * warmth + .22 * tint))
    private val saturation = grade.effective(Adjustment.Saturation)
    private val vibrance = grade.effective(Adjustment.Vibrance)
    private val grain = grade.effective(Adjustment.Grain) * 32f
    private val vignette = grade.effective(Adjustment.Vignette)
    private val sharpness = grade.effective(Adjustment.Sharpness) * 1.3f
    private val denoise = grade.effective(Adjustment.Denoise)
    private val hasDetail = sharpness > 0f || denoise > 0f
    private val colourBands = grade.filmMix()
    private val hasMix = colourBands.isNotEmpty()
    private val changeSaturation = vibrance != 0f || saturation != 0f
    private val shift = FloatArray(256)
    private val tone = FloatArray(256)
    private val mixC = FloatArray(360)
    private val mixS = FloatArray(360)
    private val mixL = FloatArray(360)
    private val xRadius = FloatArray(width) { x ->
        val d = (2f * x + 1) / width - 1
        d * d
    }

    init {
        val contrast = grade.effective(Adjustment.Contrast)
        val shadows = grade.effective(Adjustment.Shadows)
        val highlights = grade.effective(Adjustment.Highlights)
        val whites = grade.effective(Adjustment.Whites)
        val blacks = grade.effective(Adjustment.Blacks)
        val fade = grade.effective(Adjustment.Fade)
        val curve = curveLut(grade.curve)
        val film = grade.look.film?.takeIf { grade.amount > 0 }
        val response = film?.let { curveLut(it.tone) }
        val split = film?.let { curveLut(it.split.map { n -> n + 128 }) }
        val strength = grade.amount / 100f
        for (i in 0..255) {
            val v = i / 255f
            val inv = 1f - v
            val range = v * inv
            val lift = .22f * blacks * inv.pow(5) + .22f * whites * v.pow(5)
            val mids = 1.35f * contrast * range * (2f * v - 1f)
            val zones = 1.2f * range * (shadows * inv + highlights * v)
            val base = (255f * (v + lift + mids + zones)).coerceIn(0f, 255f)
            val index = base.toInt()
            var mapped = curve[index] + (curve[min(255, index + 1)] - curve[index]) * (base - index)
            if (response != null) {
                val j = mapped.toInt().coerceIn(0, 255)
                val target = response[j] + (response[min(255, j + 1)] - response[j]) * (mapped - j)
                mapped += (target - mapped) * strength
            }
            tone[i] = mapped * (1f - .3f * fade) + 52f * fade - i
            shift[i] = if (split != null) (split[i] - 128f) * strength
                else (grade.look.lowTint * inv + grade.look.highTint * v) * strength
        }
        if (hasMix) prepareMixer()
    }

    private fun prepareMixer() {
        val bands = Band.entries
        for (h in 0..359) {
            val left = bands.indexOfLast { it.degrees <= h }
            val right = (left + 1) % bands.size
            val a = colourBands[bands[left]] ?: Mix()
            val b = colourBands[bands[right]] ?: Mix()
            val end = if (right == 0) 360 else bands[right].degrees
            val t = (h - bands[left].degrees).toFloat() / (end - bands[left].degrees)
            val w = t * t * (3f - 2f * t)
            val angle = Math.toRadians((a.hue + (b.hue - a.hue) * w) * .42)
            val s = 1f + (a.saturation + (b.saturation - a.saturation) * w) * .01f
            mixC[h] = cos(angle).toFloat() * s
            mixS[h] = sin(angle).toFloat() * s
            mixL[h] = (a.luminance + (b.luminance - a.luminance) * w) * .003f
        }
    }

    /** Keep the previous and next source row intact for a consistent detail kernel across strips. */
    fun row(previous: IntArray, current: IntArray, next: IntArray, result: IntArray, y: Int) {
        val dy = (2f * y + 1) / height - 1
        val yRadius = dy * dy
        for (x in current.indices) {
            val pixel = current[x]
            val alpha = pixel and -0x1000000
            if (alpha == 0) {
                result[x] = pixel
                continue
            }
            var r = red[pixel ushr 16 and 255]
            var g = green[pixel ushr 8 and 255]
            var b = blue[pixel and 255]
            val luma = .2126f * r + .7152f * g + .0722f * b
            val index = min(255, (luma + .5f).toInt())
            var common = tone[index]
            if (hasDetail) {
                val neighbours = (luminance(previous[x]) + luminance(next[x]) +
                    luminance(current[max(0, x - 1)]) + luminance(current[min(current.lastIndex, x + 1)])) * .25f
                val diff = luminance(pixel) - neighbours
                val smooth = (1f - abs(diff) / 36f).coerceAtLeast(0f)
                common += diff.coerceIn(-34f, 34f) * (sharpness - denoise * smooth)
            }
            if (changeSaturation || hasMix) {
                val high = max(r, max(g, b))
                val low = min(r, min(g, b))
                val delta = high - low
                if (hasMix && delta > .1f) {
                    val sector = when (high) {
                        r -> (g - b) / delta
                        g -> 2f + (b - r) / delta
                        else -> 4f + (r - g) / delta
                    }
                    val hue = ((sector * 60f + 360.5f).toInt()) % 360
                    // Rotate chroma around the grey axis and retain the original relative luminance.
                    val c = mixC[hue]
                    val s = mixS[hue] * .57735027f
                    val rr = (r - luma) * c + (b - g) * s
                    val gg = (g - luma) * c + (r - b) * s
                    val bb = (b - luma) * c + (g - r) * s
                    val centre = luma - (.2126f * rr + .7152f * gg + .0722f * bb)
                    r = centre + rr
                    g = centre + gg
                    b = centre + bb
                    common += delta * mixL[hue]
                }
                if (changeSaturation) {
                    val sat = (1f + saturation) * (1f + vibrance * (1f - delta / max(high, 1f)))
                    r = luma + (r - luma) * sat
                    g = luma + (g - luma) * sat
                    b = luma + (b - luma) * sat
                }
            }
            if (vignette != 0f) {
                val distance = ((xRadius[x] + yRadius - .12f) * .6f).coerceIn(0f, 1f)
                val amount = distance * distance * (3f - 2f * distance)
                common -= vignette * amount * .8f * if (vignette > 0) luma else (255f - luma)
            }
            if (grain > 0f) {
                // Deterministic monochrome grain prevents shimmer while scrubbing a slider.
                var bits = x * 374761393 + y * 668265263
                bits = (bits xor (bits ushr 13)) * 1274126177
                bits = bits xor (bits ushr 16)
                common += ((bits and 255) + (bits ushr 8 and 255) - 255) * (grain / 255f)
            }
            val split = shift[index]
            val rr = (r + common + split + .5f).toInt().coerceIn(0, 255)
            val gg = (g + common + .5f).toInt().coerceIn(0, 255)
            val bb = (b + common - split + .5f).toInt().coerceIn(0, 255)
            result[x] = alpha or (rr shl 16) or (gg shl 8) or bb
        }
    }
}
