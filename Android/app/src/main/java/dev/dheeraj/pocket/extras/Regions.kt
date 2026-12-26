package dev.dheeraj.pocket.extras

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Unit coordinates in an upright image. Both preview and export use the same regions. */
internal data class Region(val l: Float, val t: Float, val r: Float, val b: Float) {
    init { require(l in 0f..r && r <= 1 && t in 0f..b && b <= 1) }
    val width get() = r - l
    val height get() = b - t
    val midX get() = (l + r) * .5f
    val midY get() = (t + b) * .5f

    fun contains(x: Float, y: Float) = x in l..r && y in t..b

    /** Move the entire box, stopping at the image edge without losing its size. */
    fun move(dx: Float, dy: Float): Region {
        val a = (l + dx).coerceIn(0f, 1f - width)
        val c = (t + dy).coerceIn(0f, 1f - height)
        return Region(a, c, (a + width).coerceAtMost(1f), (c + height).coerceAtMost(1f))
    }

    fun pad(px: Float, py: Float) = Region(max(0f, l - px), max(0f, t - py), min(1f, r + px), min(1f, b + py))

    /** Corners take precedence. For very small boxes the nearest corner wins. */
    fun corner(x: Float, y: Float, toleranceX: Float, toleranceY: Float): Int {
        val a = if (x <= midX) l else r
        val c = if (y <= midY) t else b
        if (abs(x - a) > toleranceX || abs(y - c) > toleranceY) return -1
        return (if (x > midX) 1 else 0) + (if (y > midY) 2 else 0)
    }

    fun resize(handle: Int, x: Float, y: Float): Region {
        require(handle in 0..3)
        return enclosing(if (handle % 2 == 1) l else r, if (handle >= 2) t else b, x, y)
    }

    fun pixels(w: Int, h: Int): IntArray {
        require(w > 0 && h > 0)
        return intArrayOf(floor(l * w).toInt(), floor(t * h).toInt(), ceil(r * w).toInt(), ceil(b * h).toInt())
    }

    companion object {
        fun enclosing(x: Float, y: Float, u: Float, v: Float) = Region(
            min(x, u).coerceIn(0f, 1f), min(y, v).coerceIn(0f, 1f),
            max(x, u).coerceIn(0f, 1f), max(y, v).coerceIn(0f, 1f))

        fun centered(x: Float, y: Float, width: Float, height: Float): Region {
            val w = width.coerceIn(0f, 1f)
            val h = height.coerceIn(0f, 1f)
            return Region(0f, 0f, w, h).move(x - w / 2, y - h / 2)
        }
    }
}

internal data class Cover(val bounds: Region, val white: Boolean = false)

/** Check full OCR lines so a phone number split into two or more words is never only half covered. */
internal object HideHints {
    private val mail = Regex("""[^\s@]+[\t ]?@[\t ]?[\p{L}\d-]+(?:\.[\p{L}\d-]+)*""")
    private val number = Regex("""(?:\d[ \t()\u00A0./-]{0,3}){7,19}""")
    private val account = Regex("""(?i)\b(?:a/c|acct|account|aadhaar|pan|passcode|otp|verification code|password|cvv|cvc|upi|ifsc|pin code|pin|iban|passport|swift code)\b[^\n]{0,36}[\d*:•]""")
    private val id = Regex("""\b(?:[A-Z]{5}\d{4}[A-Z]|[A-Z]{4}0[A-Z0-9]{6})\b""")
    fun sensitive(text: String): Boolean {
        val value = text.take(1_024)
        return mail.containsMatchIn(value) || number.containsMatchIn(value) ||
            account.containsMatchIn(value) || id.containsMatchIn(value)
    }
}
