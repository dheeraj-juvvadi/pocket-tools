package dev.dheeraj.pocket.download.ui

import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.Quality
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.roundToInt

/** Decimal storage units. Keep the exact byte count for totals and free-space checks. */
internal data class MediaSize(val bytes: Long?, val estimated: Boolean = false) {
    val value: String = bytes?.let { formatBytes(it, estimated) } ?: "Size unknown"
    val label: String = if (bytes != null && estimated) "~$value" else value
    val spoken: String = if (bytes != null && estimated) "About $value" else value
}

private val units = listOf("B", "kB", "MB", "GB", "TB", "PB", "EB")
private val twoDigits = MathContext(2, RoundingMode.HALF_UP)

internal fun formatBytes(bytes: Long, estimated: Boolean = false): String {
    var amount = BigDecimal.valueOf(bytes.coerceAtLeast(0))
    var unit = 0
    while (amount >= BigDecimal.valueOf(1000) && unit < units.lastIndex) {
        amount = amount.movePointLeft(3)
        unit++
    }
    val places = when {
        unit == 0 || amount >= BigDecimal.valueOf(100) -> 0
        unit >= 3 && amount < BigDecimal.TEN -> 2
        else -> 1
    }
    val rounded = if (estimated) amount.round(twoDigits) else amount.setScale(places, RoundingMode.HALF_UP)
    if (rounded >= BigDecimal.valueOf(1000) && unit < units.lastIndex) return "1 ${units[unit + 1]}"
    return "${rounded.stripTrailingZeros().toPlainString()} ${units[unit]}"
}

internal fun combinedSize(qualities: Collection<Quality>): MediaSize {
    if (qualities.isEmpty()) return MediaSize(null)
    var total = 0L
    var estimate = false
    for (quality in qualities) {
        val size = quality.bytes ?: return MediaSize(null)
        if (size < 0L || size > Long.MAX_VALUE - total) return MediaSize(null)
        total += size
        estimate = estimate || quality.estimated
    }
    return MediaSize(total, estimate)
}

internal fun mediaTime(seconds: Double?): String? {
    if (seconds == null || !seconds.isFinite() || seconds <= 0) return null
    val duration = seconds.roundToInt().coerceAtLeast(1)
    val hours = duration / 3600
    val minutes = (duration / 60) % 60
    val suffix = (duration % 60).toString().padStart(2, '0')
    return if (hours == 0) "$minutes:$suffix" else "$hours:${minutes.toString().padStart(2, '0')}:$suffix"
}

internal fun facts(vararg values: String?): String =
    values.filterNot { it.isNullOrBlank() }.joinToString(" · ")

internal val Quality.formatName: String
    get() = fileExtension.uppercase()

internal val EngineError.canRetry: Boolean
    get() = when (this) {
        EngineError.INVALID_LINK, EngineError.SIGN_IN_REQUIRED, EngineError.PROTECTED,
        EngineError.REGION_BLOCKED, EngineError.UNSUPPORTED, EngineError.NEEDS_FULL_EDITION,
        EngineError.NO_MEDIA, EngineError.SITE_CHANGED, EngineError.NOT_FOUND, EngineError.INSECURE, EngineError.REFUSED -> false
        else -> true
    }
