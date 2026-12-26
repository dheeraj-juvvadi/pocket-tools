package dev.dheeraj.pocket.sync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** A cut is indexed by its original catalog slot, even on mirrored rows. */
internal data class Cut(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun left(span: Int) = (x * span).roundToInt()
    fun right(span: Int) = ((x + width) * span).roundToInt()
    fun top(span: Int) = (y * span).roundToInt()
    fun bottom(span: Int) = ((y + height) * span).roundToInt()

    fun relativeY(pixel: Float, span: Int, gap: Int): Float =
        ((pixel - top(span)) / (bottom(span) - top(span) - gap).coerceAtLeast(1)).coerceIn(0f, 1f)

    fun pixelY(fraction: Float, span: Int, gap: Int): Float =
        top(span) + fraction * (bottom(span) - top(span) - gap)

    fun visible(origin: Int, span: Int, gap: Int, start: Int, end: Int) =
        origin + bottom(span) - gap > start && origin + top(span) < end
}

internal fun mosaicHeight(width: Int, gap: Int, ratio: Float) = ((width + gap) * ratio).roundToInt()

internal data class MosaicFrame(val start: Int, val cuts: List<Cut>, val height: Float, val cover: Int = -1) {
    fun itemAt(x: Float, y: Float): Int {
        val u = x.coerceIn(0f, .999999f)
        val v = y.coerceIn(0f, .999999f)
        val slot = cuts.indexOfFirst { u >= it.x && u < it.x + it.width && v >= it.y && v < it.y + it.height }
        return start + if (slot < 0) cuts.lastIndex else slot
    }
}

// A screen capture can predate the visual index. Break equal scores in favour
// of the playable clip when a poster and a video share the same rating.
internal fun MediaTile.coverRank(): Int {
    if (item.cover == 0 || ScreenshotFolder.isCaptureName(item.name)) return 0
    return (item.cover ?: 1) * 2 + if (item.kind == "video") 1 else 0
}

/** Row membership never depends on an asynchronously loaded score. A pair of
 * rows shares a single cover, which remains in its original row and pager. */
internal class MosaicPlan(val columns: Int, val count: Int, val varied: Boolean = true, private val mirror: Boolean = false) {
    private val joinTail = varied && count > columns && count % columns == 1
    val rows = (count + columns - 1) / columns - if (joinTail) 1 else 0
    fun start(row: Int) = row * columns
    fun size(row: Int) = if (row == rows - 1) count - start(row) else columns
    fun rowOf(item: Int) = minOf(item / columns, (rows - 1).coerceAtLeast(0))

    fun frame(row: Int, tile: (Int) -> MediaTile?): MosaicFrame {
        val first = start(row)
        val n = size(row)
        fun strip(across: Int, height: Float) = MosaicFrame(first,
            List(n) { Cut(it.toFloat() / across, 0f, 1f / across, 1f) }, height)
        if (!varied) return strip(columns, 1f / columns)
        if (n == 1) {
            val item = tile(first)
            val rank = item?.coverRank() ?: 0
            val height = when {
                rank == 0 -> 1f / columns
                rank < 4 || item?.item?.shape == "wide" -> .51f
                else -> .69f
            }
            return MosaicFrame(first, listOf(Cut(0f, 0f, 1f, 1f)), height, if (rank == 0) -1 else 0)
        }

        val pair = row / 2
        val from = start(pair * 2)
        val end = if (pair * 2 + 2 >= rows) count else start(pair * 2 + 2)
        var pick = -1
        var best = 0
        var rated = false
        for (index in from until end) {
            val candidate = tile(index) ?: return strip(n, 1f / maxOf(n, columns))
            if (candidate.item.cover != null) rated = true
            val rank = candidate.coverRank()
            if (rank > best) {
                best = rank
                pick = index
            }
        }
        // Keep a modest opening crop for older, unscored libraries. Ordinary
        // and utility ratings never earn a feature simply by being first.
        if (pick !in first until first + n || best < 4 && (rated || pair != 0)) {
            return strip(n, 1f / maxOf(n, columns))
        }
        val shape = tile(pick)?.item?.shape
        val right = mirror != (pair % 2 == 1)
        val slot = pick - first
        val span = 3f / maxOf(3, n)
        val width = when {
            n == 2 -> if (shape == "tall") .56f else .62f
            shape == "tall" -> .52f * span
            shape == "wide" -> .68f * span
            else -> .64f * span
        }
        val height = when (shape) {
            "tall" -> .70f
            "wide" -> .44f
            else -> if (n == 2) .54f else .64f
        } * span
        val rest = 1f - width
        val split = n / 2
        val cuts = List(n) { i ->
            if (i == slot) Cut(if (right) rest else 0f, 0f, width, 1f)
            else {
                val offset = if (i < slot) i else i - 1
                val top = offset < split
                val across = if (top) split else n - 1 - split
                val cell = rest / across
                val x = (if (right) 0f else width) + cell * (if (top) offset else offset - split)
                Cut(x, if (top) 0f else .5f, cell, if (n == 2) 1f else .5f)
            }
        }
        return MosaicFrame(first, cuts, height, slot)
    }
}

/** A timeline stores one entry per calendar group, never one object per photograph.
 * Item positions are catalog offsets. Row positions are only used by LazyColumn. */
internal class PhotoTimeline(
    val columns: Int,
    val count: Int,
    days: List<Pair<Long, Int>>,
    val months: Boolean = false,
    varied: Boolean = true,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    class Section(val first: Int, val row: Int, val stamp: Long?, val plan: MosaicPlan)
    private val groups = ArrayList<Section>()
    val rows: Int

    init {
        require(columns >= 2 && count >= 0)
        var first = 0
        var row = 0
        fun push(stamp: Long?, size: Int) {
            if (size <= 0) return
            val adaptive = varied && !months && stamp != null
            val mirror = stamp != null && (stamp / 86_400_000L) % 2L != 0L
            val plan = MosaicPlan(columns, size, varied = adaptive, mirror = mirror)
            groups.add(Section(first, row, stamp, plan))
            first += size
            row += plan.rows
        }
        // The count and the histogram are separate reads. During sync they may
        // briefly disagree. Never attribute a picture to somebody else's day.
        if (days.isEmpty() || days.any { it.second <= 0 } || days.sumOf { it.second.toLong() } != count.toLong()) {
            push(null, count)
        } else if (!months) {
            for ((date, size) in days) push(date, size)
        } else {
            var marker: Long? = null
            var stamp = 0L
            var length = 0
            for ((date, size) in days) {
                val month = if (date <= 0L) Long.MIN_VALUE else Instant.ofEpochMilli(date).atZone(zone).run {
                    year * 12L + monthValue
                }
                if (month != marker) {
                    push(stamp, length)
                    stamp = date
                    marker = month
                    length = 0
                }
                length += size
            }
            push(stamp, length)
        }
        rows = row
    }

    private inline fun section(at: Int, start: (Section) -> Int): Section {
        var low = 0
        var high = groups.lastIndex
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (start(groups[middle]) <= at) low = middle else high = middle - 1
        }
        return groups[low]
    }

    fun group(row: Int) = section(row) { it.row }
    fun start(row: Int): Int {
        if (rows == 0) return 0
        val safe = row.coerceIn(0, rows - 1)
        val group = group(safe)
        return group.first + group.plan.start(safe - group.row)
    }
    fun rowOf(index: Int): Int {
        if (count == 0) return 0
        val safe = index.coerceIn(0, count - 1)
        val group = section(safe) { it.first }
        return group.row + group.plan.rowOf(safe - group.first)
    }
}

/** Already sorted, bounded search results can be grouped without another read. */
internal fun photoDays(items: List<MediaTile>, zone: ZoneId = ZoneId.systemDefault()): List<Pair<Long, Int>> {
    val days = ArrayList<Pair<Long, Int>>()
    var last: LocalDate? = null
    var stamp = 0L
    var count = 0
    for (tile in items) {
        val date = tile.item.date
        val day = if (date <= 0L) null else Instant.ofEpochMilli(date).atZone(zone).toLocalDate()
        if (count == 0 || day != last) {
            if (count > 0) days.add(stamp to count)
            stamp = date
            count = 0
            last = day
        }
        count++
    }
    if (count > 0) days.add(stamp to count)
    return days
}

internal fun photoHeading(
    stamp: Long,
    month: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
    locale: Locale = Locale.getDefault(),
): String {
    if (stamp <= 0L) return "Undated"
    val day = Instant.ofEpochMilli(stamp).atZone(zone).toLocalDate()
    return when {
        month -> day.format(DateTimeFormatter.ofPattern("MMMM yyyy", locale))
        day == today -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.year == today.year -> day.format(DateTimeFormatter.ofPattern("EEE, d MMM", locale))
        else -> day.format(DateTimeFormatter.ofPattern("d MMM yyyy", locale))
    }
}
