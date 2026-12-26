package dev.dheeraj.pocket.download.ui

import dev.dheeraj.pocket.download.engine.MediaItem
import dev.dheeraj.pocket.download.engine.Plan
import dev.dheeraj.pocket.download.engine.Quality
import dev.dheeraj.pocket.download.engine.Quality.Kind
import kotlin.math.roundToInt

/** Position in the source is the identity. A playlist can contain the same item more than once. */
internal data class MediaPick(val index: Int, val item: MediaItem, val quality: Quality) {
    val size = MediaSize(quality.bytes?.takeIf { it >= 0 }, quality.estimated)
}

/** An audio track, a video resolution (including its high frame rate), or a mixed set of originals. */
internal data class QualityLevel(val kind: Kind?, val height: Int? = null, val rate: Int? = null) {
    val reading: String get() = when {
        kind == null -> "Mixed"
        kind == Kind.AUDIO -> "Audio"
        height == null -> "Original"
        height == 2160 -> "4K"
        height == 4320 -> "8K"
        else -> "${height}p"
    }

    val shortLabel: String get() = when {
        rate != null -> "${reading}·$rate"
        height == null -> reading
        else -> reading.removeSuffix("p")
    }

    val description: String get() {
        val name = when (height) {
            4320, 2160 -> "${height}p Ultra HD"
            1440 -> "Quad HD"
            1080 -> "Full HD"
            720 -> "HD"
            480, 360 -> "Standard definition"
            240, 144 -> "Low resolution"
            else -> "Video"
        }
        return facts(name, rate?.let { "$it fps" })
    }

    companion object {
        fun of(quality: Quality) = QualityLevel(
            quality.kind, quality.height,
            quality.fps?.takeIf { it.isFinite() && it > 31 }?.roundToInt()
        )
    }
}

/** Everything derived from a stop is calculated once, outside the drag path. */
internal class QualityChoice(val level: QualityLevel, val picks: Map<Int, MediaPick>) {
    private val single = picks.values.singleOrNull()?.quality
    val size = combinedSize(picks.values.map { it.quality })
    val reading = level.reading
    val description = when (level.kind) {
        Kind.AUDIO -> single?.label?.takeUnless { it == "Audio" } ?: "Sound only"
        Kind.VIDEO -> if (level.height == null) "Source video" else level.description
        null -> "Video and audio files"
    }
    val label = level.shortLabel
    private val formats = picks.values.map { it.quality.formatName }.distinct().joinToString(", ")
    val formatDetails = facts(
        formats,
        picks.values.map { it.quality.codec }.distinct().singleOrNull(),
        picks.values.map { it.quality.fps }.distinct().singleOrNull()
            ?.takeIf { it.isFinite() && it > 0 }?.let { "${it.roundToInt()} fps" }
    )
    // The engine briefly keeps a second copy of an exact-size file while finalising it.
    val spaceRequired = maxOf(size.bytes ?: 0, picks.values.maxOf { it.quality.workingBytes })
    val extractsAudio = picks.values.any { (it.quality.plan as? Plan.File)?.extractAudio == true }
    val sourceBytes = if (extractsAudio) single?.downloadBytes else null
    val spoken = facts(reading, description, formatDetails, size.spoken)
    val limits: Map<Int, String> = buildMap {
        for ((index, pick) in picks) {
            val actual = pick.quality
            val target = level.height ?: continue
            val height = actual.height
            when {
                height == null -> put(index, "Original")
                height < target -> put(index, "${actual.label} max")
                height > target -> put(index, "${actual.label} min")
                level.rate != QualityLevel.of(actual).rate -> put(index, actual.label)
            }
        }
    }
}

private val levelOrder = compareBy<QualityLevel>({ it.height ?: 0 }, { it.rate ?: 0 })

/**
 * Pick the highest available class no greater than the requested one. When a source has only
 * larger originals, show that minimum explicitly. Never replace an audio track with a video.
 */
private fun chooseAt(available: List<Quality>, target: QualityLevel): Quality {
    val videos = available.filter { it.kind == Kind.VIDEO }
    if (target.kind == Kind.AUDIO || videos.isEmpty()) return available.first { it.kind == Kind.AUDIO }
    if (target.height == null) {
        if (target.kind == Kind.VIDEO) videos.firstOrNull { it.height == null }?.let { return it }
        return videos.maxBy { it.height ?: 0 }
    }
    val ranked = videos.filter { it.height != null }.sortedBy { it.height }
    val selectedHeight = ranked.lastOrNull { it.height!! <= target.height }?.height
        ?: ranked.firstOrNull()?.height
    val matches = videos.filter { it.height == selectedHeight }.sortedBy { it.fps ?: 0.0 }
    return matches.lastOrNull { (QualityLevel.of(it).rate ?: 0) <= (target.rate ?: 0) } ?: matches.first()
}

internal fun qualityChoices(selected: Map<Int, MediaItem>): List<QualityChoice> {
    if (selected.isEmpty() || selected.values.any { it.qualities.isEmpty() }) return emptyList()
    val audio = selected.values.all { item -> item.qualities.any { it.kind == Kind.AUDIO } }
    val video = selected.values.all { item -> item.qualities.any { it.kind == Kind.VIDEO } }
    val levels = buildList {
        if (audio) add(QualityLevel(Kind.AUDIO))
        if (video) {
            val originals = selected.values.all { item ->
                item.qualities.any { it.kind == Kind.VIDEO && it.height == null }
            }
            if (originals) add(QualityLevel(Kind.VIDEO))
            addAll(selected.values.asSequence().flatMap { it.qualities.asSequence() }
                .filter { it.kind == Kind.VIDEO && it.height != null }
                .map(QualityLevel::of).distinct().sortedWith(levelOrder))
        }
        if (isEmpty()) add(QualityLevel(null))
    }
    return levels.map { level ->
        QualityChoice(level, selected.mapValues { (index, item) ->
            MediaPick(index, item, chooseAt(item.qualities, level))
        })
    }
}

internal fun List<QualityChoice>.preferredIndex(
    height: Int, audio: Boolean, previous: QualityLevel? = null
): Int {
    require(isNotEmpty())
    indexOfFirst { it.level == previous }.takeIf { it >= 0 }?.let { return it }
    if (previous?.kind == Kind.AUDIO || (previous == null && audio)) {
        indexOfFirst { it.level.kind == Kind.AUDIO }.takeIf { it >= 0 }?.let { return it }
    }
    val limit = previous?.height ?: height
    return indexOfLast {
        it.level.kind == Kind.VIDEO && (limit == 0 || (it.level.height ?: 0) <= limit)
    }.takeIf { it >= 0 } ?: indexOfFirst { it.level.kind == Kind.VIDEO }.coerceAtLeast(0)
}

internal fun QualityChoice.consequence(choices: List<QualityChoice>, screenPixels: Int): String? {
    if (limits.isNotEmpty()) {
        if (limits.values.distinct().size == 1) {
            val limit = limits.values.first()
            if (limit.endsWith(" max")) {
                return "${limits.size} of ${picks.size} limited to ${limit.removeSuffix(" max")}."
            }
        }
        return "${limits.size} of ${picks.size} will use a different quality."
    }
    if (level.kind != Kind.VIDEO) return null
    val height = level.height ?: return null
    val fullHd = choices.firstOrNull { it.level.height == 1080 && it.level.rate == level.rate }?.size
    if (height < 1080 && size.bytes != null && fullHd?.bytes != null &&
        !size.estimated && !fullHd.estimated && size.bytes < fullHd.bytes / 2) {
        return "Less than half the size of 1080p."
    }
    if (screenPixels > 0 && height > screenPixels) return "Higher resolution than this screen."
    return null
}
