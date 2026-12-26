package dev.dheeraj.pocket.extras

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Number of rows removed at each side of a join, in common-width image coordinates. */
internal data class Seam(val end: Int = 0, val start: Int = 0, val matched: Boolean = false) {
    init { require(end >= 0 && start >= 0) }
    val total get() = start + end
}

/** Sample the interior of each scanline, ignoring the outer edges where scroll bars and rounded corners live. */
internal class Strip(val height: Int, val row: IntArray) {
    init { require(height > 0 && row.size == height * COLUMNS) }

    val texture = IntArray(height) { y ->
        var low = 255
        var high = 0
        var spread = 0
        var last = row[y * COLUMNS]
        for (col in 0 until COLUMNS) {
            val value = row[y * COLUMNS + col]
            low = min(low, value)
            high = max(high, value)
            spread += abs(value - last)
            last = value
        }
        min(100, min(high - low, spread / 2))
    }

    fun distance(a: Int, other: Strip, b: Int): Int {
        val left = a * COLUMNS
        val right = b * COLUMNS
        var sum = 0
        for (c in 0 until COLUMNS) sum += abs(row[left + c] - other.row[right + c])
        return sum / COLUMNS
    }

    companion object { const val COLUMNS = 28 }
}

internal object ScreenshotMatch {
    /**
     * Look for one consistent translation. A fixed status bar above and a toolbar below can coexist with
     * the moving content. Flat backgrounds, unrelated captures and equally good alignments are ambiguous,
     * so leave them untrimmed for the user.
     */
    fun between(a: Strip, b: Strip, check: () -> Unit = {}): Seam {
        val n = min(a.height, b.height)
        if (n < 80) return Seam()

        fun repeated(bottom: Boolean): Int {
            var gap = 0
            var lastMatch = 0
            for (i in 0 until n / 5) {
                val x = if (bottom) a.height - 1 - i else i
                val y = if (bottom) b.height - 1 - i else i
                if (a.distance(x,b,y) <= 3) {
                    gap = 0
                    lastMatch = i + 1
                } else if (++gap >= 6) break
            }
            return lastMatch
        }
        val top = repeated(false)
        val bottom = repeated(true)
        val shortest = max(34, n / 30)
        val maxOverlap = n - max(8, n / 50)
        val minOverlap = top + bottom + shortest
        if (minOverlap > maxOverlap) return Seam()
        val scores = FloatArray(maxOverlap + 1)
        var peak = 0f
        var choice = 0
        for (overlap in minOverlap..maxOverlap) {
            if (overlap % 48 == 0) check()
            val shift = a.height - overlap
            val end = overlap - bottom
            val step = max(1, (end - top) / 100)
            var matches = 0
            var informative = 0
            var error = 0
            var y = top
            while (y < end) {
                val i = y + shift
                if (max(a.texture[i], b.texture[y]) >= 15) {
                    val diff = a.distance(i, b, y)
                    informative++
                    if (diff <= 7) matches++
                    error += min(32, diff)
                }
                y += step
            }
            if (informative < 7 || matches * 100 < 76 * informative) continue
            val quality = matches.toFloat() / informative - error / (informative * 85f)
            // Exact pixels carry more evidence than a plausible repeated list or chat template.
            // Two exact contenders still tie, so genuinely repetitive images need manual placement.
            val exact = if (error == 0 && (top until end).all { row ->
                    val from = (row + shift) * Strip.COLUMNS
                    val to = row * Strip.COLUMNS
                    (0 until Strip.COLUMNS).all { a.row[from + it] == b.row[to + it] }
                }) .18f else 0f
            val score = if (exact > 0) 1f + exact else quality * (.86f + .14f * min(informative, 30) / 30)
            scores[overlap] = score
            if (score > peak) {
                peak = score
                choice = overlap
            }
        }
        if (peak < .73f) return Seam()
        for (i in minOverlap..maxOverlap) {
            if (abs(i - choice) > 3 && scores[i] > peak - .064f) return Seam()
        }
        return Seam(bottom, choice - bottom, true)
    }
}

internal data class BandCrop(val top: Int, val bottom: Int) {
    init { require(top >= 0 && bottom > top) }
    val height get() = bottom - top
}

internal data class StitchPlan(
    val width: Int, val heights: List<Int>, val seams: List<Seam>
) {
    init {
        require(width in 1..4096 && heights.size in 1..20 && heights.all { it in 1..48_000 })
        require(seams.size + 1 == heights.size)
    }
    val cuts = heights.mapIndexed { i, h ->
        BandCrop(seams.getOrNull(i - 1)?.start ?: 0, h - (seams.getOrNull(i)?.end ?: 0))
    }
    val height = cuts.sumOf { it.height }

    /** Changing one seam never trims away the adjacent part the user already approved. */
    fun limit(index: Int, cutUpper: Boolean): Int {
        val page = if (cutUpper) index else index + 1
        val room = max(1, min(24, heights[page] / 8))
        val available = if (cutUpper) heights[page] - cuts[page].top else cuts[page].bottom
        return max(0, available - room)
    }

    fun adjust(index: Int, cutUpper: Boolean, value: Int): StitchPlan {
        val v = value.coerceIn(0, limit(index, cutUpper))
        val old = seams[index]
        val next = if (cutUpper) old.copy(end = v, matched = false) else old.copy(start = v, matched = false)
        return copy(seams = seams.toMutableList().apply { set(index, next) })
    }

    fun output(budget: Long, maxWidth: Int = width): SizeOfCopy {
        val ratio = minOf(1.0, maxWidth.toDouble() / width, 30_000.0 / height, sqrt(budget.toDouble() / height / width))
        val w = max(1, (width * ratio).toInt())
        val h = max(1, (height.toDouble() * w / width).roundToInt())
        require(h <= 32_767 && h * w.toLong() <= budget + w)
        return SizeOfCopy(w, h)
    }
}

internal data class SizeOfCopy(val width: Int, val height: Int)
