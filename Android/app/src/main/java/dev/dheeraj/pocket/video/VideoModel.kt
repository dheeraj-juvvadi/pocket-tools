package dev.dheeraj.pocket.video

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A line about what just happened. [wrong] when something failed. */
internal class Note(val text: String, val wrong: Boolean)

/** An open video and everything that reads from it. */
internal class Editing(val source: VideoSource, val film: Film, val desk: Desk, val player: ClipPlayer, private val stills: Stills?) {
    /** Pictures along the film strip, evenly spaced. */
    var tiles by mutableStateOf<List<Bitmap?>>(emptyList())
        private set

    /** Stands in for the player until it has drawn something, and for good if it can't play this video. */
    var poster by mutableStateOf<Bitmap?>(null)
        private set

    private var lastTileSize: Pair<Int, Int>? = null

    /** Fills [count] pictures, spread out first, so the whole strip takes shape quickly. */
    suspend fun fill(count: Int, width: Int, height: Int) {
        if (stills == null || lastTileSize == (width to height) && tiles.size == count && tiles.none { it == null }) return
        lastTileSize = width to height
        val pictures = arrayOfNulls<Bitmap>(count)
        suspend fun put(at: Int, exact: Boolean) {
            val time = film.firstUs + (film.lengthUs - film.firstUs) * (2 * at + 1) / (2 * count)
            stills.near(time, width, height, exact)?.let {
                pictures[at] = it
                tiles = pictures.toList()
            }
        }
        val order = spread(count)
        for (at in order) put(at, exact = false)
        // Neighbours look alike when keyframes are further apart than the pictures.
        for (at in order) {
            val picture = pictures[at] ?: continue
            if (listOfNotNull(pictures.getOrNull(at - 1), pictures.getOrNull(at + 1)).any(picture::sameAs)) put(at, exact = true)
        }
    }

    suspend fun standIn() = snapshotFlow { desk.headUs to (player.failed || poster == null) }.collectLatest { (time, needed) ->
        if (needed) stills?.near(time, POSTER, POSTER, exact = true)?.let { poster = it }
    }

    private companion object {
        const val POSTER = 960
    }
}

/** 0 until [count] in an order that halves the gaps: the middle, then the quarters, and so on. */
internal fun spread(count: Int): List<Int> {
    val order = LinkedHashSet<Int>()
    var parts = 2
    while (order.size < count) {
        for (part in 1 until parts step 2) order += count * part / parts
        parts *= 2
        if (parts > count * 4) order += 0 until count
    }
    return order.toList()
}

/** One tool with one video at a time. */
internal class VideoModel(private val app: Application, val tool: VideoTool) : ViewModel() {
    private val exporter = Exporter(app)

    var editing by mutableStateOf<Editing?>(null)
        private set
    var opening by mutableStateOf(false)
        private set
    var note by mutableStateOf<Note?>(null)
        private set

    /** How much of a save is done. Null when none is running. */
    var progress by mutableStateOf<Float?>(null)
        private set
    var saved by mutableStateOf<Saved?>(null)
        private set

    private var uri: Uri? = null
    private var supplied: String? = null
    private var visit: Job? = null
    private var saving: Job? = null
    private var reported: Saved? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { exporter.tidy() }
    }

    /** Opens what the host passed in, or what was open before Android closed the app. */
    fun start(initial: Uri?, before: Bundle) {
        if (uri == null) before.getString(URI)?.let { kept ->
            supplied = before.getString(SUPPLIED)
            open(Uri.parse(kept), before)
        }
        if (initial != null && initial.toString() != supplied) {
            supplied = initial.toString()
            open(initial)
        }
    }

    fun bookmark() = Bundle().apply {
        putString(URI, uri?.toString())
        putString(SUPPLIED, supplied)
        editing?.desk?.let {
            putLong(START, it.startUs)
            putLong(END, it.endUs)
            putLong(HEAD, it.headUs)
        }
    }

    fun open(next: Uri, before: Bundle? = null) {
        saving?.cancel()
        visit?.cancel()
        editing = null
        saved = null
        note = null
        opening = true
        uri = next
        visit = viewModelScope.launch {
            try {
                work(next, before)
            } catch (e: VideoProblem) {
                uri = null
                note = Note(e.message, wrong = true)
                opening = false
            }
        }
    }

    private suspend fun work(uri: Uri, before: Bundle?): Nothing = coroutineScope {
        val (source, film) = withContext(Dispatchers.IO) {
            val source = VideoSource(app, uri)
            source to source.read(exporter::wrapper)
        }
        refusal(film)?.let { throw it }
        val starts = MutableStateFlow<Ask?>(null)
        val frames = MutableStateFlow<Ask?>(null)
        val stills = withContext(Dispatchers.IO) {
            try {
                Stills(source)
            } catch (_: RuntimeException) {
                null
            }
        }
        val player = ClipPlayer(app, source, audible = when (tool) {
            VideoTool.Mute -> false
            VideoTool.Trim -> film.soundFits
            else -> film.sound != null
        })
        val desk = Desk(tool, film, ask = { which, time -> (if (which == Marker.Start) starts else frames).value = Ask(time) }, show = player::show)
        val open = Editing(source, film, desk, player, stills)
        try {
            editing = open
            opening = false
            if (tool == VideoTool.Trim || tool == VideoTool.Frame) launch { serve(open, starts, frames) }
            launch { open.standIn() }
            launch { follow(open) }
            if (before != null && before.containsKey(START)) desk.restore(before.getLong(START), before.getLong(END), before.getLong(HEAD))
            else desk.select(desk.marker)
            awaitCancellation()
        } finally {
            if (editing === open) editing = null
            player.release()
            stills?.close()
        }
    }

    private fun refusal(film: Film): VideoProblem? = when {
        tool == VideoTool.Mute && film.sound == null -> VideoProblem("This video has no sound, so there’s nothing to take out.")
        tool == VideoTool.Audio && film.sound == null -> VideoProblem("This video has no sound to save.")
        tool == VideoTool.Audio && film.sound?.mime != Tracks.AAC ->
            VideoProblem("The sound in this video is ${Tracks.codec(film.sound?.mime.orEmpty())}. Pocket saves AAC sound as it is and doesn’t convert other kinds.")
        (tool == VideoTool.Trim || tool == VideoTool.Mute) && film.wrapper == null -> film.cannotWrite()
        else -> null
    }

    /** Its own object each time, so asking again for the same place counts as a new question. */
    private class Ask(val timeUs: Long)

    private suspend fun serve(open: Editing, starts: Flow<Ask?>, frames: Flow<Ask?>) {
        val film = open.film
        val lane = Dispatchers.IO.limitedParallelism(1)
        val index = attempt(lane) { FrameIndex(open.source, film) }
        try {
            coroutineScope {
                launch {
                    if (tool == VideoTool.Trim) attempt(lane) { check -> index?.wholeRun(MARKS, check) }?.let(open.desk::give)
                    starts.filterNotNull().collect { ask ->
                        val run = attempt(lane) { index?.runAround(ask.timeUs) }
                        // Without an answer from the file, the beginning is the one start that is certain.
                        open.desk.give(run ?: KeyframeRun(longArrayOf(film.firstUs), first = true, last = true))
                    }
                }
                launch {
                    frames.filterNotNull().collectLatest { ask ->
                        val window = attempt(lane) { check -> index?.windowAround(ask.timeUs, check) }
                        open.desk.give(window ?: evenFrames(ask.timeUs, film.firstUs, film.lengthUs, film.frameUs))
                    }
                }
            }
        } finally {
            withContext(NonCancellable + lane) { index?.close() }
        }
    }

    /** Null when the file couldn't be read. Its permission can be withdrawn at any moment. */
    private suspend fun <T> attempt(lane: CoroutineDispatcher, read: (check: () -> Unit) -> T): T? = withContext(lane) {
        val job = currentCoroutineContext()
        try {
            read { job.ensureActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun follow(open: Editing) {
        var ran = false
        snapshotFlow { open.player.playing to open.player.positionUs }.collect { (playing, position) ->
            if (playing) open.desk.follow(position)
            // Pausing rests on a real frame where that matters.
            else if (ran && tool == VideoTool.Frame) open.desk.reach(Marker.Head, position)
            else if (ran) open.desk.follow(position)
            ran = playing
        }
    }

    fun playOrPause() {
        val open = editing ?: return
        val desk = open.desk
        if (open.player.playing) open.player.pause()
        else if (tool == VideoTool.Trim) open.player.play(desk.startUs, desk.endUs, desk.headUs)
        else open.player.play(desk.firstUs, desk.lengthUs, desk.headUs)
    }

    fun suggestedName(): String {
        val film = editing?.film
        val extension = when (tool) {
            VideoTool.Audio -> Wrapper.M4a.extension
            VideoTool.Frame -> "jpg"
            else -> (film?.wrapper ?: Wrapper.Mp4).extension
        }
        return Names.result(tool, film?.name, extension, editing?.desk?.headUs ?: 0)
    }

    fun suggestedMime(): String = when (tool) {
        VideoTool.Audio -> Wrapper.M4a.mime
        VideoTool.Frame -> "image/jpeg"
        else -> (editing?.film?.wrapper ?: Wrapper.Mp4).mime
    }

    /** Makes the result and puts it in [to], the empty document that the save dialog created. */
    fun save(to: Uri) {
        if (saving?.isActive == true) return
        note = null
        progress = 0f
        saving = viewModelScope.launch {
            var draft: Draft? = null
            try {
                // After Android closed the app behind the dialog, the video first has to be opened again.
                val open = snapshotFlow { editing?.takeIf { !it.desk.waiting } to opening }.first { (ready, busy) -> ready != null || !busy && editing == null }.first
                    ?: throw VideoProblem("The video isn’t open any more. Choose it again.")
                open.player.pause()
                val desk = open.desk
                draft = when (tool) {
                    VideoTool.Trim -> exporter.copy(open.source, open.film, tool, desk.startUs, desk.cutUs) { progress = it / 2 }
                    VideoTool.Frame -> exporter.picture(open.source, desk.headUs)
                    else -> exporter.copy(open.source, open.film, tool, null, null) { progress = it / 2 }
                }
                saved = exporter.deliver(draft, to, open.source) { progress = 0.5f + it / 2 }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { exporter.abandon(to) }
                throw e
            } catch (e: VideoProblem) {
                withContext(Dispatchers.IO) { exporter.abandon(to) }
                note = Note(e.message, wrong = true)
            } finally {
                progress = null
                draft?.let { withContext(NonCancellable + Dispatchers.IO) { it.file.delete() } }
            }
        }
    }

    fun stop() {
        if (saving?.isActive != true) return
        saving?.cancel()
        note = Note("Stopped. Nothing was saved.", wrong = false)
    }

    /** Hands a result to the host once, whatever happens to the screen in the meantime. */
    fun report(onSaved: (Uri, String) -> Unit) {
        val done = saved ?: return
        if (reported === done) return
        reported = done
        onSaved(done.uri, done.name)
    }

    fun backToEditing() {
        saved = null
    }

    fun complain(text: String) {
        note = Note(text, wrong = true)
    }

    fun dismissNote() {
        note = null
    }

    private companion object {
        const val URI = "uri"
        const val SUPPLIED = "supplied"
        const val START = "start"
        const val END = "end"
        const val HEAD = "head"

        /** As many keyframe marks as still read as separate marks under the strip. */
        const val MARKS = 60
    }
}
