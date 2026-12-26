package dev.dheeraj.pocket.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.Locale
import kotlinx.coroutines.delay

/** Carries the mute choice from one video to the next until Pocket closes. */
private var startMuted = false

/**
 * One full-length video. The platform player can block while it opens, seeks or closes, so it has its own thread.
 * Compose state below changes only on the main thread. Everything marked as the player's belongs to that thread.
 */
@Stable
private class MoviePlayer(
    private val context: Context, private val uri: Uri?, private val clip: ByteArray?, start: Long, play: Boolean, val audioOnly: Boolean,
) {
    val silent = clip != null
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private var thread: HandlerThread? = null
    @Volatile private var work: Handler? = null

    /** What the person asked for. [playing] is what is really happening. */
    var wanted by mutableStateOf(play)
        private set
    var playing by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var drawn by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(start)
        private set
    var duration by mutableLongStateOf(0L)
        private set
    var ratio by mutableFloatStateOf(16f/9f)
        private set
    var muted by mutableStateOf(silent || (!audioOnly && startMuted))
        private set
    private var beforeHold = play
    private var dragging = false

    // The player's thread owns these.
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var focus: AudioFocusRequest? = null
    private var held = false
    private var prepared = false
    private var running = false
    private var desired = false
    private var interrupted = false
    private var ended = false
    private var quiet = silent || (!audioOnly && startMuted)
    private var seeking = false
    private var waiting = start>0
    private var target = start
    private var exact = true

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(if (audioOnly) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE).build()

    fun saved() = longArrayOf(position,if (wanted || beforeHold) 1L else 0L)

    fun open() {
        if (work!=null) return
        val fresh = HandlerThread("pocket-movie").apply { start() }
        thread = fresh
        work = Handler(fresh.looper)
        post { prepare() }
    }

    private fun post(block: () -> Unit) { work?.post(block) }
    private fun onMain(block: () -> Unit) { main.post(block) }

    private fun prepare() = guarded {
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change -> focusChanged(change) },work!!).build()
        val fresh = MediaPlayer().also { player = it }
        fresh.setAudioAttributes(attributes)
        fresh.setOnPreparedListener { media -> guarded preparedCallback@{
            if (player !== media) return@preparedCallback
            if (silent && (media.videoWidth <= 0 || media.videoHeight <= 0 || media.duration !in 1..6200)) {
                fail()
                return@preparedCallback
            }
            media.isLooping = silent
            prepared = true
            shape(media.videoWidth,media.videoHeight)
            media.setVolume(if (quiet) 0f else 1f,if (quiet) 0f else 1f)
            surface?.let(media::setSurface)
            val length = media.duration.toLong().coerceAtLeast(0L)
            onMain { duration = length; ready = true }
            // Show the opening frame even when nothing starts by itself.
            if (!desired) waiting = true
            pump()
            update()
        } }
        fresh.setOnVideoSizeChangedListener { _,w,h -> shape(w,h) }
        fresh.setOnSeekCompleteListener { seeking = false; pump() }
        fresh.setOnInfoListener { _,what,_ ->
            if (what==MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) onMain { drawn = true }
            false
        }
        fresh.setOnCompletionListener {
            if (prepared) {
                running = false
                desired = false
                ended = true
                release(focusOnly=true)
                onMain { wanted = false; beforeHold = false; playing = false; position = duration }
            }
        }
        fresh.setOnErrorListener { _,_,_ -> fail(); true }
        if (clip != null) fresh.setDataSource(ClipSource(clip)) else fresh.setDataSource(context, requireNotNull(uri))
        fresh.prepareAsync()
    }

    private fun shape(w: Int,h: Int) {
        if (w>0 && h>0) onMain { ratio = w.toFloat()/h }
    }

    private fun focusChanged(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> interrupted = false
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> interrupted = true
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Another app took over for good. Only the person can start this again.
                held = false
                interrupted = false
                desired = false
                onMain { wanted = false; beforeHold = false }
            }
            else -> return // Android lowers the volume itself for a short notification.
        }
        update()
    }

    /** Brings the player in line with what is wanted, once it has a file, a surface and the audio focus. */
    private fun update() = guarded {
        val current = player
        if (current!=null && prepared) {
            val go = desired && !interrupted && (audioOnly || surface != null)
            if (go && !running) {
                // If another app has exclusive focus a video can still start
                // muted. For an audio file, wait for an intentional retry.
                if (!quiet && !acquire()) {
                    if (audioOnly) {
                        desired = false
                        onMain { wanted = false; beforeHold = false }
                        return@guarded
                    }
                    quiet = true
                    current.setVolume(0f, 0f)
                    onMain { muted = true }
                }
                if (ended) { ended = false; current.seekTo(0) }
                current.start()
                running = true
                work?.removeCallbacks(watch)
                work?.post(watch)
            } else if (!go && running) {
                current.pause()
                running = false
            }
            if (!running && !interrupted) release(focusOnly=true)
            val now = running
            onMain { playing = now }
        }
    }

    private fun acquire(): Boolean {
        val request = focus ?: return false
        if (!held) held = audio.requestAudioFocus(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return held
    }

    private fun release(focusOnly: Boolean) {
        if (held) focus?.let(audio::abandonAudioFocusRequest)
        held = false
        if (focusOnly) return
        prepared = false
        running = false
        player?.release()
        player = null
        surface = null
    }

    private val watch = object : Runnable {
        override fun run() {
            if (!running) return
            guarded {
                if (!seeking && !waiting) {
                    val now = player?.currentPosition?.toLong() ?: 0L
                    onMain { if (playing && !dragging) position = now }
                }
                work?.postDelayed(this,120)
            }
        }
    }

    /** One seek at a time. While it is on its way only the latest request is kept. */
    private fun pump() = guarded {
        if (prepared && !seeking && waiting) {
            waiting = false
            seeking = true
            ended = false
            player?.seekTo(target,if (exact) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_CLOSEST_SYNC)
        }
    }

    private fun fail() {
        runCatching { release(focusOnly=true) }
        prepared = false
        running = false
        desired = false
        onMain { playing = false; wanted = false; failed = true }
    }

    private inline fun guarded(block: () -> Unit) {
        try { block() } catch (_: Exception) { fail() }
    }

    fun drive(run: Boolean) = post {
        desired = run
        if (!run) interrupted = false
        update()
    }

    fun toggle() {
        val next = !wanted
        if (next && duration>0 && position>=duration) position = 0
        wanted = next
        beforeHold = next
    }

    /** The screen went away. Playback waits for the person to come back and press play. */
    fun hold() {
        beforeHold = wanted
        wanted = false
        drive(false)
    }

    fun pause() {
        wanted = false
        beforeHold = false
        drive(false)
    }

    fun seek(value: Long,precise: Boolean=true) {
        val next = value.coerceIn(0L,maxOf(0L,duration))
        position = next
        post {
            target = next
            exact = precise
            waiting = true
            pump()
        }
    }

    fun scrubbing(value: Boolean) { dragging = value }
    fun frameAvailable() { if (!drawn) drawn = true }

    fun mute(value: Boolean) {
        if (silent) return
        muted = value
        if (!audioOnly) startMuted = value
        post {
            quiet = value
            guarded {
                if (prepared) player?.setVolume(if (value) 0f else 1f,if (value) 0f else 1f)
                if (value) {
                    interrupted = false
                    release(focusOnly=true)
                } else if (running && !acquire()) {
                    desired = false
                    onMain { wanted = false }
                }
            }
            update()
        }
    }

    fun attach(next: Surface) {
        drawn = false
        post {
            guarded {
                surface = next
                if (prepared) {
                    player?.setSurface(next)
                    // A paused player draws nothing on a new surface until it seeks.
                    if (!desired && !waiting) {
                        target = player?.currentPosition?.toLong() ?: 0L
                        exact = true
                        waiting = true
                        pump()
                    }
                }
            }
            update()
        }
    }

    /** TextureView returns ownership to this thread. Let the decoder release
     * its surface in FIFO order without ever blocking a swipe on the UI thread. */
    fun detach(old: Surface, texture: SurfaceTexture) {
        val queued = work?.post {
            try {
                if (surface === old) {
                    surface = null
                    guarded { if (prepared) player?.setSurface(null) }
                    update()
                }
            } finally {
                old.release()
                texture.release()
            }
        } == true
        if (!queued) {
            old.release()
            texture.release()
        }
    }

    fun close() {
        val ending = thread
        post {
            desired = false
            try { release(focusOnly=false) } catch (_: Exception) { }
            work = null
            ending?.quitSafely()
        }
        thread = null
    }
}

private fun clock(ms: Long): String {
    val s = ms.coerceAtLeast(0L)/1000
    return if (s>=3600) String.format(Locale.ROOT,"%d:%02d:%02d",s/3600,s/60%60,s%60)
        else String.format(Locale.ROOT,"%d:%02d",s/60,s%60)
}

private const val JUMP = 10_000L

/**
 * Plays a video already on this phone, inside Pocket. It fills [modifier] and leaves the letterbox transparent,
 * so give it a black parent. Leaving composition releases the decoder and the audio focus.
 *
 * @param active false pauses without losing the place, for a page being swiped away.
 * @param autoplay starts as soon as the first frame is ready.
 * @param onControls follows the transport, so a parent can hide its own bars with it.
 * @param audioOnly keeps the transport visible without attaching a video surface.
 */
@Composable
internal fun PocketVideo(uri: Uri,modifier: Modifier=Modifier,active: Boolean=true,autoplay: Boolean=true,
                         onControls: (Boolean) -> Unit={}, audioOnly: Boolean = false) {
    MoviePlayback(uri, null, modifier, active, autoplay, 0.dp, onControls, audioOnly)
}

/** Preserve trailing-lambda calls made before the audio-only option was added. */
@Composable
internal fun PocketVideo(uri: Uri, modifier: Modifier = Modifier, active: Boolean = true,
                         autoplay: Boolean = true, onControls: (Boolean) -> Unit) =
    PocketVideo(uri, modifier, active, autoplay, onControls, audioOnly = false)

/** The clip never gets a file URI. It uses the same scrubber and decoder as
 * a saved movie, without requesting audio focus or changing the mute choice. */
@Composable
internal fun GalleryVideo(uri: Uri?, clip: ByteArray?, active: Boolean, bottom: Dp, onControls: (Boolean) -> Unit) {
    MoviePlayback(uri, clip, Modifier, active, true, bottom, onControls, false)
}

@Composable
private fun MoviePlayback(uri: Uri?, clip: ByteArray?, modifier: Modifier, active: Boolean, autoplay: Boolean,
                          bottom: Dp, onControls: (Boolean) -> Unit, audioOnly: Boolean) {
    val app = LocalContext.current.applicationContext
    var attempt by remember(uri, clip) { mutableIntStateOf(0) }
    val player = rememberSaveable(uri, clip, attempt, audioOnly, saver = Saver<MoviePlayer, LongArray>(
        save = { it.saved() }, restore = { MoviePlayer(app, uri, clip, it[0], it[1] == 1L, audioOnly) }
    )) { MoviePlayer(app, uri, clip, 0L, autoplay, audioOnly) }
    // Opened by an effect, so a composition that is thrown away never starts a decoder.
    DisposableEffect(player) {
        player.open()
        onDispose { player.close() }
    }
    var resumed by remember(player) { mutableStateOf(false) }
    LifecycleResumeEffect(player) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            player.hold()
        }
    }
    DisposableEffect(player) {
        // Unplugged headphones must not send the sound to the speaker.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context,intent: Intent) { if (!player.muted) player.pause() }
        }
        ContextCompat.registerReceiver(app,receiver,IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { app.unregisterReceiver(receiver) }
    }
    val view = LocalView.current
    DisposableEffect(view,player.playing) {
        val before = view.keepScreenOn
        if (player.playing) view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }

    val touch = LocalHapticFeedback.current
    var shown by remember(player) { mutableStateOf(true) }
    var drag by remember(player) { mutableStateOf<Float?>(null) }
    var jump by remember(player) { mutableLongStateOf(0L) }
    var taps by remember(player) { mutableIntStateOf(0) }
    val spoken = remember(app) { app.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled==true }
    val notify by rememberUpdatedState(onControls)
    val visible = audioOnly || shown || player.failed || spoken
    LaunchedEffect(player,player.wanted,active,resumed,drag!=null) { player.drive(player.wanted && active && resumed && drag==null) }
    LaunchedEffect(visible) { notify(visible) }
    LaunchedEffect(player,shown,player.playing,drag!=null,taps) {
        if (!audioOnly && shown && player.playing && drag==null) { delay(2800); shown = false }
    }
    // Stopping brings the controls back once. A tap can still clear them from a paused frame.
    LaunchedEffect(player,player.wanted) { if (!player.wanted) shown = true }
    LaunchedEffect(player,jump,taps) { if (jump!=0L) { delay(700); jump = 0L } }
    fun skip(by: Long) {
        if (!player.ready || player.failed) return
        // Repeated taps in one direction add up. Turning around starts again.
        jump = if (jump!=0L && (jump>0)==(by>0)) jump+by else by
        taps++
        touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
        player.seek(player.position+by)
    }

    Box(modifier.fillMaxSize().background(if (player.drawn && bottom > 0.dp) Color.Black else Color.Transparent).semantics {
        contentDescription = if (audioOnly) { if (player.playing) "Audio playing" else "Audio paused" }
            else if (player.silent) { if (player.playing) "Playing silent clip" else "Silent clip paused" }
            else if (player.playing) "Video playing" else "Video paused"
        customActions = listOf(
            CustomAccessibilityAction("Back 10 seconds") { skip(-JUMP); true },
            CustomAccessibilityAction("Forward 10 seconds") { skip(JUMP); true })
    }.pointerInput(player) {
        detectTapGestures(onDoubleTap={ skip(if (it.x<size.width/2) -JUMP else JUMP) },onTap={ if (!audioOnly) shown = !shown })
    },contentAlignment=Alignment.Center) {
        if (player.failed) {
            Column(Modifier.background(Color.Black.copy(alpha=.72f),RoundedCornerShape(18.dp)).padding(20.dp),
                horizontalAlignment=Alignment.CenterHorizontally) {
                Text(if (audioOnly) "This audio can’t play here" else "This video can’t play here",color=Color.White,style=MaterialTheme.typography.titleMedium)
                Text("It may have moved, or this phone doesn’t support its format.",Modifier.widthIn(max=260.dp).padding(top=4.dp),
                    color=Color.LightGray,style=MaterialTheme.typography.bodySmall)
                TextButton({ attempt++ },colors=ButtonDefaults.textButtonColors(contentColor=Color.White)) { Text("Try again") }
            }
            return@Box
        }
        if (!audioOnly) key(player) {
            AndroidView(factory={ context -> TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var current: Surface? = null
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture,w: Int,h: Int) {
                        current = Surface(texture).also(player::attach)
                    }
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        val old = current ?: return true
                        current = null
                        player.detach(old, texture)
                        return false
                    }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture,w: Int,h: Int)=Unit
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = player.frameAvailable()
                }
            } },modifier=Modifier.aspectRatio(player.ratio,matchHeightConstraintsFirst=player.ratio<1f)
                .graphicsLayer { alpha = if (player.drawn) 1f else .001f })
        }
        if (jump!=0L) Text((if (jump>0) "+" else "−")+kotlin.math.abs(jump)/1000+" s",
            Modifier.align(if (jump>0) Alignment.CenterEnd else Alignment.CenterStart).padding(horizontal=28.dp)
                .background(Color.Black.copy(alpha=.62f),CircleShape).padding(horizontal=16.dp,vertical=10.dp),
            color=Color.White,style=MaterialTheme.typography.titleSmall)
        if (!player.ready) CircularProgressIndicator(Modifier.size(28.dp),color=Color.White,strokeWidth=2.dp)
        AnimatedVisibility(visible && player.ready,Modifier.fillMaxSize(),enter=fadeIn(tween(120)),exit=fadeOut(tween(160))) {
            MovieControls(player, drag, { player.scrubbing(it != null); drag = it }, bottom) {
                taps++; touch.performHapticFeedback(HapticFeedbackType.ContextClick)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MovieControls(player: MoviePlayer,drag: Float?,dragged: (Float?) -> Unit,bottom: Dp,used: () -> Unit) {
    val t = MaterialTheme.typography
    val plate = Color.Black.copy(alpha=.7f)
    val ended = player.duration>0 && player.position>=player.duration && !player.playing
    Box(Modifier.fillMaxSize()) {
        if (player.audioOnly) IconButton({ used(); player.toggle() },Modifier.align(Alignment.Center).size(68.dp).background(plate,CircleShape)) {
            Icon(when { player.playing -> Icons.Outlined.Pause; ended -> Icons.Outlined.Replay; else -> Icons.Outlined.PlayArrow },
                when { player.playing -> "Pause"; ended -> "Play again"; else -> "Play" },Modifier.size(34.dp),tint=Color.White)
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = bottom).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(horizontal=12.dp,vertical=10.dp).widthIn(max=640.dp).fillMaxWidth()
            .background(plate,RoundedCornerShape(16.dp)).padding(start=if (player.audioOnly) 14.dp else 2.dp,end=2.dp),verticalAlignment=Alignment.CenterVertically) {
            if (!player.audioOnly) IconButton({ used(); player.toggle() }) {
                val running = player.playing || drag != null && player.wanted
                Icon(when { running -> Icons.Outlined.Pause; ended -> Icons.Outlined.Replay; else -> Icons.Outlined.PlayArrow },
                    when { running -> "Pause"; ended -> "Play again"; else -> "Play" }, Modifier.size(24.dp), tint = Color.White)
            }
            val now = drag?.toLong() ?: player.position
            val length = player.duration
            Text(clock(now),color=Color.White,style=t.labelMedium)
            Slider(value=(drag ?: player.position.toFloat()).coerceIn(0f,maxOf(1f,length.toFloat())),
                onValueChange={ dragged(it); player.seek(it.toLong(),precise=false) },
                onValueChangeFinished={ player.seek(player.position); dragged(null); used() },
                valueRange=0f..maxOf(1f,length.toFloat()),enabled=length>0,
                thumb = {
                    Box(Modifier.size(if (drag == null) 12.dp else 16.dp).background(Color.White,CircleShape))
                },
                track = { slider ->
                    val fraction = (slider.value / length.coerceAtLeast(1).toFloat()).coerceIn(0f,1f)
                    Box(Modifier.fillMaxWidth().height(if (drag == null) 4.dp else 6.dp)
                        .background(Color.White.copy(alpha=.32f),CircleShape)) {
                        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.primary,CircleShape))
                    }
                },
                modifier=Modifier.weight(1f).padding(horizontal=10.dp).semantics {
                    contentDescription = if (player.audioOnly) "Audio position" else "Video position"
                    stateDescription = clock(now)+" of "+clock(length)
                })
            Text(clock(length),color=Color.LightGray,style=t.labelMedium)
            if (player.silent) Icon(Icons.AutoMirrored.Outlined.VolumeOff, "Silent preview",
                Modifier.padding(horizontal = 12.dp).size(20.dp), tint = Color.LightGray)
            else IconButton({ used(); player.mute(!player.muted) }) {
                Icon(if (player.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                    if (player.muted) "Unmute" else "Mute",Modifier.size(21.dp),tint=Color.White)
            }
        }
    }
}
