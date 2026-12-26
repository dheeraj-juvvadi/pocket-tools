package dev.dheeraj.pocket.sync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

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
            // A single opening crop gives the latest set some space. Keep the rest
            // uniform, especially when a library has many very short days.
            val lead = varied && first == 0 && columns == 3 && size >= 3
            val plan = MosaicPlan(columns, size, varied = lead)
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
