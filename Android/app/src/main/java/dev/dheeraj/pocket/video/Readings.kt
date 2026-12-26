package dev.dheeraj.pocket.video

import java.util.Locale

/** Times as people read them. */
internal object Clock {
    /** 0:12.480, and 1:02:34.120 from an hour up. */
    fun exact(us: Long): String {
        val ms = (us.coerceAtLeast(0) + 500) / 1000
        return whole(ms / 1000) + ".%03d".format(Locale.ROOT, ms % 1000)
    }

    /** 0:12.4, for something in motion. */
    fun rough(us: Long): String {
        val tenths = us.coerceAtLeast(0) / 100_000
        return whole(tenths / 10) + "." + tenths % 10
    }

    /** 0:42 */
    fun total(us: Long): String = whole((us.coerceAtLeast(0) + 500_000) / 1_000_000)

    /** 12.6 s, 4 min 12 s, 1 h 2 min */
    fun length(us: Long): String {
        val tenths = (us.coerceAtLeast(0) + 50_000) / 100_000
        if (tenths < 600) return "${tenths / 10}.${tenths % 10} s"
        val seconds = (us + 500_000) / 1_000_000
        return if (seconds < 3600) "${seconds / 60} min ${seconds % 60} s" else "${seconds / 3600} h ${seconds / 60 % 60} min"
    }

    /** Words for a screen reader. */
    fun spoken(us: Long): String {
        val ms = (us.coerceAtLeast(0) + 500) / 1000
        val minutes = ms / 60_000
        val hours = minutes / 60
        val seconds = "%.2f".format(Locale.ROOT, ms % 60_000 / 1000.0).trimEnd('0').trimEnd('.')
        return listOfNotNull(
            if (hours > 0) counted(hours, "hour") else null,
            if (minutes % 60 > 0) counted(minutes % 60, "minute") else null,
            if (seconds == "1") "1 second" else "$seconds seconds",
        ).joinToString(" ")
    }

    private fun counted(number: Long, unit: String) = if (number == 1L) "1 $unit" else "$number ${unit}s"

    private fun whole(seconds: Long): String {
        val minutes = seconds / 60
        return if (minutes < 60) "%d:%02d".format(Locale.ROOT, minutes, seconds % 60)
        else "%d:%02d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60, seconds % 60)
    }
}

internal object Bytes {
    fun format(bytes: Long): String = when {
        bytes < 1_000 -> "$bytes B"
        bytes < 999_500 -> "${(bytes + 500) / 1_000} KB"
        bytes < 9_950_000 -> "%.1f MB".format(Locale.ROOT, bytes / 1e6)
        bytes < 999_500_000 -> "${(bytes + 500_000) / 1_000_000} MB"
        else -> "%.1f GB".format(Locale.ROOT, bytes / 1e9)
    }

    /** The share of a file that [partUs] of [wholeUs] takes up, if its data is spread evenly. */
    fun share(bytes: Long?, partUs: Long, wholeUs: Long): Long? {
        if (bytes == null || bytes <= 0 || wholeUs <= 0) return null
        return (bytes * (partUs.toDouble() / wholeUs).coerceIn(0.0, 1.0)).toLong()
    }

    fun at(bitRate: Int?, us: Long): Long? = if (bitRate == null || bitRate <= 0) null else (bitRate / 8.0 * us / 1e6).toLong()
}
