package dev.dheeraj.pocket.video

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class Marker { Start, End, Head }

/**
 * Where the start, the end and the playhead are.
 *
 * A finger sends raw times. The start only rests on keyframes, the end only on clean ends, and in the frame tool the
 * playhead only on real frames. Those are read from the file: [ask] requests the stops around a time and [give] brings
 * them back a moment later. [show] puts a frame on screen.
 */
internal class Desk(
    val tool: VideoTool,
    val film: Film,
    private val ask: (Marker, Long) -> Unit,
    private val show: (Long) -> Unit,
) {
    val firstUs = film.firstUs
    val lengthUs = film.lengthUs

    /** The shortest clip. Very short videos get half of what they have. */
    val shortestUs = minOf(500_000, (lengthUs - firstUs) / 2)

    var startUs by mutableLongStateOf(firstUs)
        private set
    var endUs by mutableLongStateOf(lengthUs)
        private set
    var headUs by mutableLongStateOf(firstUs)
        private set

    /** What the wheel and the step keys move. */
    var marker by mutableStateOf(if (tool == VideoTool.Trim) Marker.Start else Marker.Head)
        private set

    /** What a finger is holding on the film strip, and exactly where that finger is. */
    var held by mutableStateOf<Marker?>(null)
        private set
    var fingerUs by mutableLongStateOf(0)
        private set

    var keyframes by mutableStateOf<KeyframeRun?>(null)
        private set
    var window by mutableStateOf<FrameWindow?>(null)
        private set

    /** The stops for the last movement haven't been read yet, so a marker may still shift. */
    var waiting by mutableStateOf(false)
        private set

    private var wantedStart = NOTHING
    private var wantedFrame = NOTHING
    private var askedAround = NOTHING

    val clipUs get() = endUs - startUs
    val untouched get() = startUs <= firstUs && endUs >= lengthUs

    /** Null when nothing is cut off the end. */
    val cutUs: Long? get() = endUs.takeIf { it < lengthUs }

    /** Whether the readings around the selected marker came from the file. */
    val exact get() = marker == Marker.Start || window?.exact != false

    private val snapsHead get() = tool == VideoTool.Frame

    fun time(marker: Marker) = when (marker) {
        Marker.Start -> startUs
        Marker.End -> endUs
        Marker.Head -> headUs
    }

    fun limits(marker: Marker): LongRange = when (marker) {
        Marker.Start -> firstUs..maxOf(firstUs, endUs - shortestUs)
        Marker.End -> minOf(lengthUs, startUs + shortestUs)..lengthUs
        Marker.Head -> firstUs..lengthUs
    }

    /** Makes the wheel and keys move [next], and shows its frame. */
    fun select(next: Marker) {
        marker = next
        lookAround(next)
        look(next)
    }

    fun grab(which: Marker) {
        held = which
        fingerUs = time(which)
        if (which != Marker.Head) marker = which
        lookAround(which)
    }

    fun drag(toUs: Long) {
        val which = held ?: return
        fingerUs = toUs.coerceIn(limits(which))
        reach(which, fingerUs)
    }

    fun letGo() {
        held = null
    }

    /** Moves [which] to the stop nearest to [timeUs], or as close as is known so far. */
    fun reach(which: Marker, timeUs: Long) {
        val goal = timeUs.coerceIn(limits(which))
        val stop = stopNear(which, goal)
        if (stop != null) {
            forget(which)
            place(which, stop)
            lookAround(which)
            return
        }
        waiting = true
        if (which == Marker.Start) {
            // Showing a start that can't be used would only make the picture jump twice.
            wantedStart = goal
            ask(which, goal)
        } else {
            wantedFrame = goal
            place(which, goal)
            askFrames(which, goal)
        }
    }

    /** One stop back or on. False when there is none, or it hasn't been read yet. */
    fun step(on: Boolean): Boolean {
        val now = time(marker)
        val stops = stops(marker)
        // The last stop can lie a moment past the length that the file claims.
        val next = (if (on) stops.firstAfter(now) else stops.lastBefore(now))?.coerceAtMost(lengthUs)
        if (next == null || next == now || next !in limits(marker)) {
            lookAround(marker)
            return false
        }
        forget(marker)
        place(marker, next)
        lookAround(marker)
        return true
    }

    /** The playhead moved because the video is playing. */
    fun follow(timeUs: Long) {
        headUs = timeUs
    }

    fun give(run: KeyframeRun) {
        // A list of all of them is never swapped for a part.
        if (keyframes?.whole != true) keyframes = run
        val wanted = wantedStart
        if (wanted != NOTHING) stopNear(Marker.Start, wanted)?.let {
            forget(Marker.Start)
            place(Marker.Start, it)
        }
    }

    fun give(read: FrameWindow) {
        window = read
        askedAround = NOTHING
        val which = if (tool == VideoTool.Trim) Marker.End else Marker.Head
        val wanted = wantedFrame
        if (wanted != NOTHING) stopNear(which, wanted)?.let {
            forget(which)
            place(which, it)
        }
    }

    /** Brings back a position from before the app was closed. The stops around it are read again. */
    fun restore(startUs: Long, endUs: Long, headUs: Long) {
        if (tool == VideoTool.Trim) {
            this.endUs = endUs.coerceIn(minOf(lengthUs, firstUs + shortestUs), lengthUs)
            if (endUs < lengthUs) reach(Marker.End, endUs)
            if (startUs > firstUs) reach(Marker.Start, startUs)
        }
        reach(Marker.Head, headUs)
    }

    /** The stop that [timeUs] belongs to. Null when that part of the file hasn't been read. */
    fun stopNear(which: Marker, timeUs: Long): Long? {
        val allowed = limits(which)
        if (which == Marker.Head && !snapsHead) return timeUs.coerceIn(allowed)
        // The end of the video is a stop that needs no reading.
        if (which == Marker.End && timeUs >= lengthUs - film.frameUs / 2) return lengthUs
        val known = if (which == Marker.Start) keyframes?.contains(timeUs) else window?.contains(timeUs)
        if (known != true) return null
        val stops = stops(which)
        val nearest = stops.nearestTo(timeUs) ?: return null
        if (nearest in allowed) return nearest
        if (nearest > allowed.last) return stops.lastBefore(allowed.last + 1)?.takeIf { it in allowed }
        // Rather a clip a few frames under the minimum than an end that leaves a gap.
        return stops.firstAfter(allowed.first - 1)?.takeIf { it in allowed } ?: nearest.takeIf { it > startUs }
    }

    fun stops(which: Marker): LongArray = when (which) {
        Marker.Start -> keyframes?.times
        Marker.End -> window?.ends
        Marker.Head -> window?.frames
    } ?: LongArray(0)

    private fun place(which: Marker, timeUs: Long) {
        val before = time(which)
        when (which) {
            Marker.Start -> startUs = timeUs
            Marker.End -> endUs = timeUs
            Marker.Head -> headUs = timeUs
        }
        if (which == Marker.Head || timeUs != before) look(which)
    }

    /** The end is the first frame that is left out, so what it shows is the one before. */
    private fun look(which: Marker) {
        val frame = when (which) {
            Marker.Start -> startUs
            Marker.End -> window?.takeIf { endUs in it }?.frames?.lastBefore(endUs) ?: (endUs - film.frameUs).coerceAtLeast(firstUs)
            Marker.Head -> headUs
        }
        headUs = frame
        show(frame)
    }

    private fun forget(which: Marker) {
        if (which == Marker.Start) wantedStart = NOTHING else wantedFrame = NOTHING
        waiting = wantedStart != NOTHING || wantedFrame != NOTHING
    }

    /** Reads ahead, so that the wheel doesn't run out of stops. */
    private fun lookAround(which: Marker) {
        val now = time(which)
        when (which) {
            Marker.Start -> {
                val run = keyframes
                if (run == null || now !in run || !run.first && run.times.count { it < now } < 5 || !run.last && run.times.count { it > now } < 5)
                    ask(which, now)
            }
            else -> if (which == Marker.End || snapsHead) {
                val known = window
                val near = known == null || now !in known ||
                    known.fromUs > firstUs && now - known.fromUs < MARGIN || !known.reachesEnd && known.toUs - now < MARGIN
                if (near) askFrames(which, now)
            }
        }
    }

    /** A window covers a good stretch, so an answer that is on its way often fits the next movement as well. */
    private fun askFrames(which: Marker, timeUs: Long) {
        if (askedAround != NOTHING && timeUs in askedAround - MARGIN..askedAround + MARGIN) return
        askedAround = timeUs
        ask(which, timeUs)
    }

    private companion object {
        const val NOTHING = Long.MIN_VALUE
        const val MARGIN = 700_000L
    }
}
