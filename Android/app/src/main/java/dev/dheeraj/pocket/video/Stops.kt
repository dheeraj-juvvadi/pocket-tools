package dev.dheeraj.pocket.video

import java.util.TreeMap

// Lookups in a sorted array of times.

internal fun LongArray.nearestTo(timeUs: Long): Long? {
    if (isEmpty()) return null
    val at = binarySearch(timeUs)
    if (at >= 0) return this[at]
    val next = -at - 1
    if (next == 0) return first()
    if (next == size) return last()
    return if (timeUs - this[next - 1] <= this[next] - timeUs) this[next - 1] else this[next]
}

internal fun LongArray.lastBefore(timeUs: Long): Long? {
    val at = binarySearch(timeUs)
    return getOrNull((if (at >= 0) at else -at - 1) - 1)
}

internal fun LongArray.firstAfter(timeUs: Long): Long? {
    val at = binarySearch(timeUs)
    return getOrNull(if (at >= 0) at + 1 else -at - 1)
}

/** Keeps the part of a sorted array from [from] to [to], both included. */
internal fun LongArray.within(from: Long, to: Long): LongArray = LongArray(count { it in from..to }).also { kept ->
    var i = 0
    for (time in this) if (time in from..to) kept[i++] = time
}

/** Keyframes with none missing in between. [first] and [last] say whether the run starts and ends where the video does. */
internal class KeyframeRun(val times: LongArray, val first: Boolean, val last: Boolean) {
    val whole get() = first && last

    operator fun contains(timeUs: Long) =
        times.isNotEmpty() && (first || timeUs >= times.first()) && (last || timeUs <= times.last())
}

/**
 * Every frame shown from [fromUs] up to [toUs].
 *
 * [frames] are in the order they are shown. [ends] are the times where a copy can stop, see [cleanEnds]. They were read
 * from the file unless [exact] is false.
 */
internal class FrameWindow(
    val fromUs: Long,
    val toUs: Long,
    val frames: LongArray,
    val keyframes: LongArray,
    val ends: LongArray,
    val reachesEnd: Boolean,
    val exact: Boolean = true,
) {
    operator fun contains(timeUs: Long) = timeUs in fromUs..toUs
}

/** Evenly spaced frames around [timeUs], for the rare video whose real ones would take too long to read. */
internal fun evenFrames(timeUs: Long, firstUs: Long, lengthUs: Long, frameUs: Long): FrameWindow {
    val total = (lengthUs - firstUs) / frameUs
    val middle = ((timeUs - firstUs) / frameUs).coerceIn(0, total)
    val from = maxOf(0, middle - 90)
    val to = minOf(total, middle + 90)
    val frames = LongArray((to - from).toInt().coerceAtLeast(1)) { firstUs + (from + it) * frameUs }
    val end = if (to == total) lengthUs else firstUs + to * frameUs
    return FrameWindow(frames.first(), end, frames, LongArray(0), frames.drop(1).toLongArray() + end, to == total, exact = false)
}

/**
 * Reads frame times from the keyframe [reader] stands on, through the keyframe that follows [untilUs].
 *
 * At most [limit] frames are read. A video whose keyframes are further apart than that gives a shorter window, or null
 * when not even a clean part of it could be read.
 */
internal fun scanFrames(
    reader: SampleReader,
    untilUs: Long,
    lengthUs: Long,
    limit: Int = 2400,
    onSample: () -> Unit = {},
): FrameWindow? {
    if (reader.track < 0) return null
    val from = reader.timeUs
    val stored = Times()
    val keyframes = Times()
    var closing = -1L
    var full = false
    var reachesEnd = false
    while (true) {
        onSample()
        if (reader.track < 0) {
            reachesEnd = true
            break
        }
        val time = reader.timeUs
        // Frames stored after the closing keyframe but shown before it still belong to this window.
        if (closing >= 0 && time > closing) break
        if (time >= from) stored.add(time)
        if (reader.keyframe && time >= from) {
            keyframes.add(time)
            if (closing < 0 && time > untilUs) closing = time
        }
        if (stored.size >= limit) {
            full = true
            break
        }
        if (!reader.advance()) {
            reachesEnd = true
            break
        }
    }
    val order = stored.toArray()
    if (order.isEmpty()) return null
    val ends = cleanEnds(order)
    val shown = order.sortedArray()
    val to = when {
        reachesEnd -> maxOf(lengthUs, shown.last() + 1)
        // Later frames may still belong before the last few, so stop where that can no longer happen.
        full -> ends.lastBefore(shown[maxOf(0, shown.size - REORDER)]) ?: return null
        else -> closing
    }
    val stops = ends.within(from + 1, to)
    return FrameWindow(
        from, to,
        frames = shown.within(from, to - 1),
        keyframes = keyframes.toArray().sortedArray().within(from, to - 1),
        ends = if (reachesEnd && stops.lastOrNull() != to) stops + to else stops,
        reachesEnd = reachesEnd,
    )
}

/** More frames than any codec here can hold back. */
private const val REORDER = 32

/** A growing list of times without boxing. */
private class Times {
    private var items = LongArray(256)
    var size = 0
        private set

    fun add(time: Long) {
        if (size == items.size) items = items.copyOf(size * 2)
        items[size++] = time
    }

    fun toArray() = items.copyOf(size)
}

internal interface KeyframeFinder {
    /** The keyframe at [timeUs] or the last one before it. */
    fun atOrBefore(timeUs: Long): Long?

    fun after(timeUs: Long): Long?
}

/** Remembers which keyframe follows which, so each one is looked up in the file once. */
internal class KeyframeMap(private val finder: KeyframeFinder) {
    private val following = TreeMap<Long, Long>()

    fun atOrBefore(timeUs: Long): Long? {
        val known = following.floorEntry(timeUs)
        if (known != null && (known.value > timeUs)) return known.key
        return finder.atOrBefore(timeUs) ?: finder.after(-1)
    }

    fun next(keyframe: Long): Long? {
        val next = following.getOrPut(keyframe) { finder.after(keyframe)?.takeIf { it > keyframe } ?: NONE }
        return next.takeIf { it != NONE }
    }

    fun previous(keyframe: Long): Long? {
        val known = following.lowerEntry(keyframe)
        if (known != null && known.value == keyframe) return known.key
        val previous = finder.atOrBefore(keyframe - APART)?.takeIf { it < keyframe } ?: return null
        following[previous] = keyframe
        return previous
    }

    fun nearest(timeUs: Long): Long? {
        val before = atOrBefore(timeUs) ?: return null
        val after = next(before) ?: return before
        return if (timeUs - before <= after - timeUs) before else after
    }

    /** An unbroken run of keyframes with up to [each] on both sides of [keyframe]. */
    fun around(keyframe: Long, each: Int): LongArray {
        val run = ArrayDeque(listOf(keyframe))
        repeat(each) { previous(run.first())?.let(run::addFirst) }
        repeat(each) { next(run.last())?.let(run::addLast) }
        return run.toLongArray()
    }

    /** Every keyframe in the file, or null when there are more than [limit]. */
    fun all(limit: Int, onEach: () -> Unit = {}): LongArray? {
        val found = Times()
        var keyframe = atOrBefore(0)
        while (keyframe != null) {
            if (found.size == limit) return null
            onEach()
            found.add(keyframe)
            keyframe = next(keyframe)
        }
        return found.toArray()
    }

    private companion object {
        const val NONE = Long.MAX_VALUE

        /** Less than the gap between two frames at 960 a second. */
        const val APART = 1_000L
    }
}
