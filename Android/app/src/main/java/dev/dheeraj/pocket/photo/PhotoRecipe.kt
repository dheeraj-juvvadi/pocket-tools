package dev.dheeraj.pocket.photo

import java.io.Serializable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class PhotoTool(val label: String) {
    Light("Light"), Colour("Colour"), Detail("Detail"), Looks("Looks"), Crop("Crop")
}

internal enum class Adjustment(
    val label: String,
    val first: Int = -100,
    val last: Int = 100,
    val step: Int = 1,
    val neutral: Int = 0
) {
    Exposure("Exposure", -300, 300, 5),
    Contrast("Contrast"), Highlights("Highlights"), Shadows("Shadows"),
    Whites("Whites"), Blacks("Blacks"),
    Warmth("Warmth"), Tint("Tint"), Vibrance("Vibrance"), Saturation("Saturation"),
    Sharpness("Sharpen", 0), Denoise("Noise reduction", 0), Vignette("Vignette"),
    Grain("Grain", 0), Fade("Fade", 0),
    Amount("Intensity", 0, 100, 1, 100),
    Angle("Straighten", -450, 450);

    fun snapped(value: Float): Int =
        ((value / step).roundToInt() * step).coerceIn(first, last)

    fun format(value: Int): String {
        val signed = value > 0 && first < 0
        val prefix = if (signed) "+" else ""
        return when (this) {
            Exposure -> prefix + String.format(Locale.US, "%.2f EV", value / 100f)
            Angle -> prefix + String.format(Locale.US, "%.1f°", value / 10f)
            Amount -> "$value%"
            else -> prefix + value
        }
    }
}

internal val lightControls = listOf(
    Adjustment.Exposure, Adjustment.Contrast, Adjustment.Highlights,
    Adjustment.Shadows, Adjustment.Whites, Adjustment.Blacks
)

internal val colourControls = listOf(
    Adjustment.Warmth, Adjustment.Tint, Adjustment.Vibrance, Adjustment.Saturation
)

internal val detailControls = listOf(
    Adjustment.Sharpness, Adjustment.Denoise, Adjustment.Vignette, Adjustment.Grain, Adjustment.Fade
)

internal enum class Band(val label: String, val degrees: Int) {
    Red("Red", 0), Orange("Orange", 30), Yellow("Yellow", 60), Green("Green", 120),
    Aqua("Aqua", 180), Blue("Blue", 230), Violet("Violet", 275), Pink("Pink", 320)
}

internal enum class MixAxis(val label: String) {
    Hue("Hue"), Saturation("Saturation"), Luminance("Luminance")
}

internal data class Mix(val hue: Int = 0, val saturation: Int = 0, val luminance: Int = 0) : Serializable {
    operator fun get(axis: MixAxis) = when (axis) {
        MixAxis.Hue -> hue
        MixAxis.Saturation -> saturation
        MixAxis.Luminance -> luminance
    }

    fun change(axis: MixAxis, value: Int) = when (axis) {
        MixAxis.Hue -> copy(hue = value.coerceIn(-100, 100))
        MixAxis.Saturation -> copy(saturation = value.coerceIn(-100, 100))
        MixAxis.Luminance -> copy(luminance = value.coerceIn(-100, 100))
    }
}

internal enum class Look(
    val label: String,
    val settings: Map<Adjustment, Int> = emptyMap(),
    val lowTint: Int = 0,
    val highTint: Int = 0
) {
    None("None"),
    FXN("FXN R", mapOf(Adjustment.Vibrance to 12, Adjustment.Grain to 4)),
    FXN2("FXN2", mapOf(Adjustment.Saturation to -6, Adjustment.Grain to 6)),
    Negative135("135 NE", mapOf(Adjustment.Vignette to 18, Adjustment.Grain to 19)),
    DBlack("D Black", mapOf(Adjustment.Grain to 24, Adjustment.Saturation to -100, Adjustment.Vignette to 10)),
    EightMM("8 mm", mapOf(Adjustment.Saturation to -11, Adjustment.Grain to 34, Adjustment.Vignette to 24)),
    CCD("CCD R", mapOf(Adjustment.Vibrance to 16, Adjustment.Sharpness to 15, Adjustment.Grain to 7)),
    Classic("D Classic", mapOf(Adjustment.Saturation to -10, Adjustment.Grain to 14)),
    CPM35("CPM35", mapOf(Adjustment.Saturation to -11, Adjustment.Grain to 11)),
    FQS("FQS R", mapOf(Adjustment.Vibrance to 17, Adjustment.Grain to 21, Adjustment.Vignette to 25)),
    Cine400("Cine 400", mapOf(Adjustment.Vibrance to 10, Adjustment.Grain to 13)),
    Coast("Coast", mapOf(
        Adjustment.Vibrance to 24, Adjustment.Contrast to 12, Adjustment.Highlights to -26,
        Adjustment.Shadows to 20, Adjustment.Warmth to -12
    ), -14, 8),
    Honey("Honey", mapOf(
        Adjustment.Warmth to 30, Adjustment.Fade to 12, Adjustment.Contrast to 10,
        Adjustment.Shadows to 16, Adjustment.Vibrance to 18
    ), 9, 14),
    Silver("Silver", mapOf(
        Adjustment.Saturation to -100, Adjustment.Contrast to 36, Adjustment.Highlights to -25,
        Adjustment.Blacks to -22, Adjustment.Grain to 12
    )),
    Alpine("Alpine", mapOf(
        Adjustment.Warmth to -20, Adjustment.Contrast to 25, Adjustment.Vibrance to 15,
        Adjustment.Tint to -9, Adjustment.Fade to 8
    ), -18, -5),
    Rose("Rose", mapOf(
        Adjustment.Tint to 20, Adjustment.Highlights to -36, Adjustment.Shadows to 34,
        Adjustment.Saturation to -16, Adjustment.Warmth to 14, Adjustment.Fade to 26
    ), -7, 18),
    Street("Street", mapOf(
        Adjustment.Contrast to 45, Adjustment.Vibrance to -38, Adjustment.Shadows to -18,
        Adjustment.Blacks to -20, Adjustment.Vignette to 36, Adjustment.Grain to 20
    ), -24, 20),
    Mist("Mist", mapOf(
        Adjustment.Contrast to -10, Adjustment.Blacks to 16, Adjustment.Tint to -8,
        Adjustment.Vibrance to -22, Adjustment.Fade to 36, Adjustment.Highlights to -24
    ), -12, 2)
}

internal val linearCurve = listOf(0, 64, 128, 192, 255)

internal data class Grade(
    val values: Map<Adjustment, Int> = emptyMap(),
    val look: Look = Look.None,
    val amount: Int = 100,
    val mixer: Map<Band, Mix> = emptyMap(),
    val curve: List<Int> = linearCurve,
    val filmGrain: Boolean = true,
    val border: FilmBorder = FilmBorder.Off
) : Serializable {
    operator fun get(key: Adjustment): Int =
        if (key == Adjustment.Amount) amount else values[key] ?: key.neutral

    fun set(key: Adjustment, raw: Int): Grade {
        val v = raw.coerceIn(key.first, key.last)
        if (key == Adjustment.Amount) return copy(amount = v)
        return copy(values = if (v == key.neutral) values - key else values + (key to v))
    }

    fun mix(band: Band, axis: MixAxis, raw: Int): Grade {
        val result = (mixer[band] ?: Mix()).change(axis, raw)
        return copy(mixer = if (result == Mix()) mixer - band else mixer + (band to result))
    }

    fun withLook(next: Look) = copy(look = next, amount = 100,
        filmGrain = if (next.film == null) true else filmGrain,
        border = if (next.film == null) FilmBorder.Off else border)

    fun point(index: Int, y: Int) = copy(
        curve = curve.toMutableList().apply { set(index, y.coerceIn(0, 255)) }
    )

    fun effective(key: Adjustment): Float {
        val preset = if (key == Adjustment.Grain && !filmGrain) 0 else look.settings[key] ?: 0
        return ((this[key] + preset * (amount / 100f)) / 100f)
            .coerceIn(key.first / 100f, key.last / 100f)
    }

    fun autoTone(histogram: IntArray): Grade {
        val count = histogram.sum()
        if (count == 0) return this
        fun quantile(p: Float): Int {
            var target = max(1, (p * count).roundToInt())
            for ((value, n) in histogram.withIndex()) {
                target -= n
                if (target <= 0) return value
            }
            return 255
        }
        val low = quantile(.06f)
        val mid = quantile(.50f)
        val high = quantile(.94f)
        val ev = (144f * log2(118f / max(8, mid))).coerceIn(-95f, 115f)
        return copy(values = values - lightControls.toSet())
            .set(Adjustment.Exposure, Adjustment.Exposure.snapped(ev))
            .set(Adjustment.Contrast, ((189 - (high - low)) / 4).coerceIn(-8, 26))
            .set(Adjustment.Shadows, ((57 - low) / 2).coerceIn(0, 28))
            .set(Adjustment.Highlights, ((209 - high) * 3 / 4).coerceIn(-35, 0))
            .set(Adjustment.Blacks, (-low / 3).coerceAtLeast(-18))
            .set(Adjustment.Whites, ((245 - high) / 4).coerceIn(0, 18))
    }
}

internal data class Dimensions(val w: Int, val h: Int) : Serializable {
    init { require(w > 0 && h > 0) }
    val pixels get() = w.toLong() * h
    val ratio get() = w.toFloat() / h
    val longest get() = max(w, h)
    val label get() = "$w × $h"

    fun limited(maxEdge: Int, maxPixels: Long = Long.MAX_VALUE): Dimensions {
        val scale = min(1.0, min(maxEdge.toDouble() / longest, sqrt(maxPixels.toDouble() / pixels)))
        return if (scale >= 1.0) this else Dimensions(
            max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt())
        )
    }

    fun turned(turns: Int) = if (turns % 2 != 0) Dimensions(h, w) else this
}

/** Bounds in the upright photo, normalised after rotation and straightening. */
internal data class Cut(
    val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f
) : Serializable {
    val width get() = right - left
    val height get() = bottom - top
    val midX get() = (left + right) / 2
    val midY get() = (top + bottom) / 2

    fun shifted(dx: Float, dy: Float): Cut {
        val x = dx.coerceIn(-left, 1f - right)
        val y = dy.coerceIn(-top, 1f - bottom)
        return Cut(left + x, top + y, right + x, bottom + y)
    }

    fun rotated() = Cut(1f - bottom, left, 1f - top, right)
    fun flipped() = Cut(1f - right, top, 1f - left, bottom)

    fun resized(width: Float, height: Float): Cut {
        val w = width.coerceIn(.01f, 1f)
        val h = height.coerceIn(.01f, 1f)
        val x = (midX - w / 2).coerceIn(0f, 1f - w)
        val y = (midY - h / 2).coerceIn(0f, 1f - h)
        return Cut(x, y, x + w, y + h)
    }

    fun scaled(scale: Float): Cut {
        val bounded = scale.coerceIn(.1f / max(width, height), 1f / max(width, height))
        return resized(width * bounded, height * bounded)
    }

    /** Direction is −1 at the leading edge, +1 at the trailing edge and 0 on the interior. */
    fun drag(xSide: Int, ySide: Int, dx: Float, dy: Float, locked: Boolean): Cut {
        if (xSide == 0 && ySide == 0) return shifted(dx, dy)
        if (locked) {
            val xScale = xSide * dx / width
            val yScale = ySide * dy / height
            val scale = 1f + if (abs(xScale) > abs(yScale)) xScale else yScale
            val xRoom = if (xSide < 0) right else if (xSide > 0) 1f - left else 1f
            val yRoom = if (ySide < 0) bottom else if (ySide > 0) 1f - top else 1f
            val maxScale = min(xRoom / width, yRoom / height)
            val s = scale.coerceIn(min(maxScale, .1f / max(width, height)), maxScale)
            val result = resized(width * s, height * s)
            return result.shifted(
                if (xSide < 0) right - result.right else if (xSide > 0) left - result.left else 0f,
                if (ySide < 0) bottom - result.bottom else if (ySide > 0) top - result.top else 0f
            )
        }
        val minW = min(.08f, width)
        val minH = min(.08f, height)
        return Cut(
            if (xSide < 0) (left + dx).coerceIn(0f, right - minW) else left,
            if (ySide < 0) (top + dy).coerceIn(0f, bottom - minH) else top,
            if (xSide > 0) (right + dx).coerceIn(left + minW, 1f) else right,
            if (ySide > 0) (bottom + dy).coerceIn(top + minH, 1f) else bottom
        )
    }
}

internal enum class Aspect(val label: String, val ratio: Float? = null) {
    Free("Free"), Original("Original"), Square("1:1", 1f), Portrait("4:5", 4f / 5),
    Wide("16:9", 16f / 9), Story("9:16", 9f / 16),
    Standard("4:3", 4f / 3), Tall("3:4", 3f / 4),
    Print("3:2", 3f / 2), PrintTall("2:3", 2f / 3), Landscape("5:4", 5f / 4);

    fun rotated() = if (ratio == null) this else entries.minBy { abs((it.ratio ?: 0f) - 1f / ratio) }
}

internal data class Frame(
    val turns: Int = 0,
    val mirror: Boolean = false,
    val angle: Int = 0,
    val cut: Cut = Cut(),
    val aspect: Aspect = Aspect.Free
) : Serializable {
    fun turn() = copy(
        turns = (turns + if (mirror) 3 else 1) % 4,
        cut = cut.rotated(), aspect = aspect.rotated()
    )

    fun flip() = copy(mirror = !mirror, angle = -angle, cut = cut.flipped())

    fun cropTo(next: Aspect, source: Dimensions): Frame {
        if (next == Aspect.Free) return copy(aspect = next)
        val r = next.ratio ?: return copy(aspect = next, cut = Cut())
        val k = r / source.turned(turns).ratio
        return copy(aspect = next, cut = cut.resized(min(1f, k), min(1f, 1f / k)))
    }

    /** Inscribe the undistorted image after straightening, so no rotated corner turns blank. */
    fun safeFraction(size: Dimensions): Float {
        val theta = Math.toRadians(abs(angle / 10.0))
        return (1.0 / (cos(theta) + sin(theta) * max(size.ratio, 1f / size.ratio))).toFloat()
    }

    fun dimensions(source: Dimensions): Dimensions {
        val size = source.turned(turns)
        val k = safeFraction(size)
        return Dimensions(
            (size.w * k * cut.width).roundToInt().coerceAtLeast(1),
            (size.h * k * cut.height).roundToInt().coerceAtLeast(1)
        )
    }
}

internal data class PhotoRecipe(val grade: Grade = Grade(), val frame: Frame = Frame()) : Serializable

internal data class EditStack<T : Any>(val past: List<T>, val current: T, val future: List<T>) : Serializable

/** One history entry per gesture, regardless of how many intermediate values are previewed. */
internal class EditHistory<T : Any>(initial: T, private val capacity: Int = 80) {
    var current: T = initial
        private set
    private var start: T? = null
    private val past = ArrayDeque<T>()
    private val future = ArrayDeque<T>()
    val canUndo get() = past.isNotEmpty() || (start != null && start != current)
    val canRedo get() = future.isNotEmpty() && (start == null || start == current)

    /** Save an unfinished drag as one edit without altering the live gesture or sharing its deques. */
    fun snapshot(): EditStack<T> {
        val origin = start?.takeIf { it != current }
        return if (origin == null) EditStack(past.toList(), current, future.toList())
        else EditStack((past + origin).takeLast(capacity), current, emptyList())
    }

    fun restore(stack: EditStack<T>) {
        start = null
        past.clear()
        past.addAll(stack.past.takeLast(capacity))
        current = stack.current
        future.clear()
        future.addAll(stack.future.takeLast(capacity - past.size))
    }

    fun preview(value: T) {
        if (start == null) start = current
        current = value
    }

    fun commit(value: T = current) {
        val before = start ?: current
        start = null
        if (before != value) {
            if (past.size >= capacity) past.removeFirst()
            past.addLast(before)
            future.clear()
        }
        current = value
    }

    fun undo() {
        commit()
        if (past.isEmpty()) return
        future.addLast(current)
        current = past.removeLast()
    }

    fun redo() {
        commit()
        if (future.isEmpty()) return
        past.addLast(current)
        current = future.removeLast()
    }
}
