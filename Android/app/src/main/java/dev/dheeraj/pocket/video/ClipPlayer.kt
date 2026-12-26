package dev.dheeraj.pocket.video

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shows single frames and plays a part of the video.
 *
 * Android's player can block for a while when it opens, seeks or closes, so it lives on a thread of its own. The state
 * below only changes on the main thread.
 */
internal class ClipPlayer(context: Context, private val source: VideoSource, private val audible: Boolean) {
    private val thread = HandlerThread("pocket-video").apply { start() }
    private val work = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)

    var playing by mutableStateOf(false)
        private set
    var positionUs by mutableLongStateOf(0)
        private set

    /** A frame is on the current surface. Until then something else has to stand in for it. */
    var drawn by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    /** Counts presses of play, so a late answer about an earlier one can't stop a newer one. */
    private var press = 0

    // Everything from here on belongs to the player's thread.
    private var answering = 0
    private var file: AssetFileDescriptor? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var seeking = false
    private var targetUs = 0L
    private var waiting = false
    private var starting = false
    private var running = false
    private var fromUs = 0L
    private var untilUs = 0L

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ if (it < 0) halt() }, work).build()

    private fun prepare() = guarded {
        val opened = source.open().also { file = it }
        val fresh = MediaPlayer().also { player = it }
        fresh.setOnPreparedListener {
            prepared = true
            if (!audible) it.setVolume(0f, 0f)
            surface?.let(it::setSurface)
            seek()
        }
        fresh.setOnSeekCompleteListener { arrived() }
        fresh.setOnCompletionListener { finish() }
        fresh.setOnInfoListener { _, what, _ ->
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) onMain { drawn = true }
            false
        }
        fresh.setOnErrorListener { _, _, _ ->
            fail()
            true
        }
        fresh.setAudioAttributes(attributes)
        fresh.setDataSource(opened)
        fresh.prepareAsync()
    }

    /** Puts one exact frame on screen. While one is on its way only the latest request is kept. */
    fun show(timeUs: Long) {
        positionUs = timeUs
        work.post {
            halt()
            targetUs = timeUs
            waiting = true
            seek()
        }
    }

    /** Plays up to [toUs] and goes back to [fromUs]. Starts at [atUs], or at the beginning when that lies outside. */
    fun play(fromUs: Long, toUs: Long, atUs: Long) {
        if (failed) return
        playing = true
        val number = ++press
        work.post {
            answering = number
            this.fromUs = fromUs
            untilUs = toUs
            starting = true
            targetUs = if (atUs >= fromUs && atUs < toUs - LAST_MOMENT_US) atUs else fromUs
            waiting = true
            seek()
        }
    }

    fun pause() {
        work.post(::halt)
    }

    fun attach(next: Surface) {
        drawn = false
        work.post {
            guarded {
                surface = next
                if (prepared) {
                    player?.setSurface(next)
                    if (!running) {
                        waiting = true
                        seek()
                    }
                }
            }
        }
    }

    /** The surface is unusable once this returns, so it waits until the player has let go of it. */
    fun detach(old: Surface) {
        val released = CountDownLatch(1)
        val queued = work.postAtFrontOfQueue {
            guarded {
                if (surface === old) {
                    surface = null
                    halt()
                    player?.setSurface(null)
                }
            }
            released.countDown()
        }
        if (queued) released.await(400, TimeUnit.MILLISECONDS)
    }

    fun release() {
        work.post {
            halt()
            prepared = false
            player?.release()
            player = null
            file?.close()
            thread.quitSafely()
        }
    }

    private fun seek() = guarded {
        if (!prepared || seeking || !waiting) return@guarded
        waiting = false
        seeking = true
        // The player lands on the first frame at or after a whole millisecond.
        player?.seekTo((targetUs.coerceAtLeast(0)) / 1000, MediaPlayer.SEEK_CLOSEST)
    }

    private fun arrived() {
        seeking = false
        if (waiting) return seek()
        // The very first frame is reported a moment before it is drawn.
        work.removeCallbacks(settled)
        work.postDelayed(settled, 120)
        if (starting) start()
    }

    private val settled = Runnable { if (surface != null) onMain { drawn = true } }

    private fun start() = guarded {
        starting = false
        if (audible && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            stopped()
            return@guarded
        }
        running = true
        player?.start()
        work.removeCallbacks(watch)
        work.post(watch)
    }

    private val watch: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val now = (player?.currentPosition ?: return) * 1000L
            if (now >= untilUs) return finish()
            onMain { if (playing) positionUs = now }
            work.postDelayed(this, 33)
        }
    }

    /** Reached the end of the part, so the next press plays it again. */
    private fun finish() {
        if (!running) return
        halt()
        val back = fromUs
        onMain { positionUs = back }
        targetUs = back
        waiting = true
        seek()
    }

    private fun halt() {
        if (!running && !starting) return
        starting = false
        stopped()
        if (!running) return
        running = false
        guarded { player?.pause() }
        audio.abandonAudioFocusRequest(focus)
    }

    private fun stopped() {
        val number = answering
        onMain { if (number == press) playing = false }
    }

    private fun fail() {
        halt()
        prepared = false
        onMain { failed = true }
    }

    private fun onMain(change: () -> Unit) {
        main.post(change)
    }

    /** The player answers a call it doesn't expect with an exception. Stills stand in for it from then on. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            prepared = false
            running = false
            starting = false
            onMain {
                playing = false
                failed = true
            }
        }
    }

    init {
        // Last, so the other thread finds everything above in place.
        work.post(::prepare)
    }

    private companion object {
        const val LAST_MOMENT_US = 200_000L
    }
}
