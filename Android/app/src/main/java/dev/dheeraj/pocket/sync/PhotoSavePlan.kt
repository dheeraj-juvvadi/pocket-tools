package dev.dheeraj.pocket.sync

import dev.dheeraj.pocket.fit.MAX_KB
import dev.dheeraj.pocket.photo.Dimensions
import dev.dheeraj.pocket.photo.ExportOptions
import java.io.Serializable
import kotlin.math.roundToInt

/** Null means untouched, not a guess at the source encoder's quality.
 * A byte limit lets Fit choose both quality and resolution. Moving either
 * manual slider leaves automatic fitting. Removing the limit restores the draft. */
internal data class PhotoSavePlan(
    val quality: Int? = null,
    val edge: Int? = null,
    val limitKB: Int? = null,
) : Serializable {
    val edited get() = quality != null || edge != null || limitKB != null
    val action get() = if (edited) "Save copy" else "Save original"

    fun withQuality(value: Int) = copy(quality = value.takeIf { it <= 100 }?.coerceAtLeast(20), limitKB = null)
    fun withEdge(value: Int, maximum: Int) = copy(edge = value.coerceIn(1, maximum).takeIf { it < maximum }, limitKB = null)

    fun export() = ExportOptions(quality = quality ?: 94, longest = edge ?: Int.MAX_VALUE)
}

internal class PhotoSaveRange(val source: Dimensions, bytes: Long?) {
    val maximum = ExportOptions().size(source)
    val minimumEdge = (maximum.longest / 10).coerceIn(1, 640)

    // Finer steps near the small upload limits, even on a multi-megabyte source.
    // The last position always disables fitting, including for very small files.
    val limits: List<Int> = run {
        val end = ((bytes?.takeIf { it > 0 } ?: source.pixels) / 1_000L).coerceIn(1, MAX_KB.toLong()).toInt()
        val low = (end / 100).coerceIn(1, 50)
        val scaled = (0..80).map { step ->
            val fraction = step / 80.0
            low + ((end - low) * fraction * fraction).roundToInt()
        }
        (scaled + listOf(10, 20, 50, 100, 200, 250, 500, 1_000, 2_000, 5_000)
            .filter { it in low..end }).distinct().sorted()
    }
}
