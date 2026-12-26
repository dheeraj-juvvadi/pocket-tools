package dev.dheeraj.pocket.extras

import java.util.Locale

/** Text such as `1-3, 7, 12-` and the zero-based pages it stands for. */
internal object PageRanges {
    /** Returns null when the text can't be read. Pages past the end are an error, not silently dropped. */
    fun parse(text: String, pageCount: Int): List<Int>? {
        val pages = LinkedHashSet<Int>()
        val parts = text.replace('–', '-').split(',', ';', '\n').map(String::trim).filter(String::isNotEmpty)
        for (part in parts) {
            val match = PART.matchEntire(part) ?: return null
            val (first, dash, last) = match.destructured
            if (first.isEmpty() && last.isEmpty()) return null
            val from = if (first.isEmpty()) 1 else first.toIntOrNull() ?: return null
            val to = if (dash.isEmpty()) from else if (last.isEmpty()) pageCount else last.toIntOrNull() ?: return null
            if (from !in 1..pageCount || to !in 1..pageCount) return null
            if (from <= to) pages += (from - 1)..<to else pages += (to - 1..<from).reversed()
        }
        return pages.toList()
    }

    fun format(pages: Iterable<Int>): String {
        val sorted = pages.sorted()
        val runs = ArrayList<IntRange>()
        for (page in sorted) {
            val last = runs.lastOrNull()
            if (last != null && page == last.last + 1) runs[runs.lastIndex] = last.first..page else runs += page..page
        }
        return runs.joinToString(", ") {
            if (it.first == it.last) "${it.first + 1}" else "${it.first + 1}-${it.last + 1}"
        }
    }

    private val PART = Regex("(\\d*)\\s*(-?)\\s*(\\d*)")
}

/** Decimal units, matching Android's own Files and Storage screens. */
internal object Sizes {
    fun format(bytes: Long): String {
        val (value, unit) = split(bytes)
        return "$value $unit"
    }

    /** The figure and its unit apart, for large display. */
    fun split(bytes: Long): Pair<String, String> = when {
        bytes < 1_000 -> "$bytes" to "B"
        bytes < 999_500 -> number(bytes / 1e3) to "KB"
        bytes < 999_500_000 -> number(bytes / 1e6) to "MB"
        else -> number(bytes / 1e9) to "GB"
    }

    /** "85% smaller", or null when the change is too small to mention. */
    fun change(before: Long, after: Long): String? {
        if (before <= 0) return null
        val percent = Math.round((before - after) * 100.0 / before)
        return when {
            percent >= 1 -> "${minOf(percent, 99)}% smaller"
            percent <= -1 -> "${-percent}% larger"
            else -> null
        }
    }

    private fun number(value: Double) =
        if (value >= 99.95) "%.0f".format(Locale.ROOT, value)
        else "%.1f".format(Locale.ROOT, value).removeSuffix(".0")
}

internal object FileNames {
    /** Removes the extension and characters that storage providers reject. */
    fun stem(name: String): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0 && name.length - dot in 2..6) name.take(dot) else name
        return stem.map { if (it in "/\\:*?\"<>|" || it.code < 32) '_' else it }.joinToString("").trim().take(80)
            .ifEmpty { "file" }
    }

    /** Keeps every name in a batch different, since they may all go into one folder. */
    fun unique(names: List<String>): List<String> {
        val taken = HashSet<String>()
        return names.map { name ->
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            generateSequence(1) { it + 1 }
                .map { if (it == 1) name else "${name.take(dot)} ($it)${name.drop(dot)}" }
                .first { taken.add(it.lowercase(Locale.ROOT)) }
        }
    }
}

internal object SizeFit {
    class Attempt<T>(val value: T, val size: Long)

    /**
     * Finds the best result no larger than [target]. Quality is spent first, down to [floor], because losing a
     * little detail is less visible than losing pixels. After that the image shrinks.
     *
     * [encode] takes a quality and a scale. Returns null when even the smallest attempt is too large.
     */
    fun <T> find(
        target: Long,
        lossy: Boolean,
        floor: Int = 45,
        smallestScale: Double = 0.05,
        encode: (quality: Int, scale: Double) -> Attempt<T>,
    ): T? {
        require(target > 0 && smallestScale > 0 && smallestScale <= 1)
        var scale = 1.0
        while (true) {
            val first = encode(if (lossy) TOP else 100, scale)
            if (first.size <= target) return first.value
            var smallest = first
            if (lossy) {
                smallest = encode(floor, scale)
                if (smallest.size <= target) {
                    var best = smallest
                    var low = floor + 1
                    var high = TOP - 1
                    while (low <= high) {
                        val middle = (low + high) / 2
                        val attempt = encode(middle, scale)
                        if (attempt.size <= target) { best = attempt; low = middle + 1 } else high = middle - 1
                    }
                    return best.value
                }
            }
            if (scale == smallestScale) return null
            // Make at least 10% progress, without skipping the last viable size.
            val step = minOf(0.9, kotlin.math.sqrt(target.toDouble() / smallest.size) * 0.97)
            scale = maxOf(smallestScale, scale * step)
        }
    }

    private const val TOP = 95
}
