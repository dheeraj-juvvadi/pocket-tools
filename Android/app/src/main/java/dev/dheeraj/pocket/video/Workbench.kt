package dev.dheeraj.pocket.video

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlin.math.roundToLong

@Composable
internal fun Workbench(open: Editing, model: VideoModel, save: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val desk = open.desk
    val film = open.film
    val tool = model.tool
    val trim = tool == VideoTool.Trim
    val canStep = trim || tool == VideoTool.Frame
    val touch = LocalHapticFeedback.current
    fun step(forward: Boolean) {
        open.player.pause()
        val moved = desk.step(forward)
        touch.performHapticFeedback(if (moved) HapticFeedbackType.SegmentTick else HapticFeedbackType.Reject)
    }
    val facts = when (tool) {
        VideoTool.Trim -> {
            val bytes = Bytes.share(film.bytes, desk.clipUs, desk.lengthUs)
            listOfNotNull(Clock.length(desk.clipUs), bytes?.let { "≈ " + Bytes.format(it) }, film.pixels).joinToString("  ·  ")
        }
        VideoTool.Audio -> film.sound?.facts.orEmpty()
        VideoTool.Frame -> "JPG  ·  " + film.pixels
        VideoTool.Mute -> "No audio  ·  " + film.pixels
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        val landscape = maxWidth > maxHeight && maxWidth > 540.dp
        val previewHeight = (maxHeight * .46f).coerceIn(180.dp, 520.dp)
        val controls = @Composable {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (!landscape) Screen(open, Modifier.fillMaxWidth().height(previewHeight), model::playOrPause)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(model::playOrPause, enabled = !open.player.failed, modifier = Modifier.background(c.surfaceContainer, CircleShape)) {
                        if (open.player.playing) Icon(Icons.Outlined.Pause, "Pause preview")
                        else Icon(Icons.Outlined.PlayArrow, "Play preview")
                    }
                    Text(Clock.rough(desk.headUs), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 12.dp))
                    Text(" / " + Clock.total(desk.lengthUs), color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.weight(1f))
                    if (canStep) {
                        IconButton({ step(false) }) { Icon(Icons.Outlined.SkipPrevious, "Previous stop") }
                        IconButton({ step(true) }) { Icon(Icons.Outlined.SkipNext, "Next stop") }
                    }
                }
                Timeline(open)
                if (trim) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (mark in listOf(Marker.Start, Marker.End)) {
                        val selected = desk.marker == mark
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                            .background(if (selected) c.primaryContainer else c.surfaceContainer)
                            .selectableForMarker(selected) { open.player.pause(); desk.select(mark); if (!selected) touch.performHapticFeedback(HapticFeedbackType.SegmentTick) }.padding(vertical = 9.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (mark == Marker.Start) "Start" else "End",
                                style = MaterialTheme.typography.labelMedium, color = if (selected) c.primary else c.onSurfaceVariant)
                            Text(Clock.exact(desk.time(mark)), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                if (tool == VideoTool.Frame) Text(Clock.exact(desk.headUs), style = MaterialTheme.typography.headlineSmall)
                Text(facts, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center)
                if (trim || open.player.failed) Text(
                    when {
                        open.player.failed -> "Playback unavailable. You can still use the filmstrip."
                        film.sound != null && !film.soundFits -> "This clip will be silent. Its audio format is incompatible."
                        else -> "The start snaps to keyframes to preserve video quality."
                    }, color = if (open.player.failed || (film.sound != null && !film.soundFits)) c.error else c.onSurfaceVariant,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
                Button(save, Modifier.fillMaxWidth().heightIn(min = 54.dp), enabled = !desk.waiting) {
                    Icon(Icons.Outlined.FileDownload, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(when (tool) {
                        VideoTool.Frame -> "Save frame"
                        VideoTool.Audio -> "Save audio"
                        VideoTool.Trim -> if (desk.untouched) "Save a copy" else "Save clip"
                        VideoTool.Mute -> "Save muted copy"
                    })
                }
            }
        }
        if (landscape) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Screen(open, Modifier.weight(1.12f).fillMaxHeight().padding(bottom = 18.dp), model::playOrPause)
            Box(Modifier.weight(1f)) { controls() }
        } else controls()
    }
}

private fun Modifier.selectableForMarker(active: Boolean, action: () -> Unit) =
    semantics { selected = active }.clickable(role = Role.RadioButton, onClick = action)

@Composable
private fun Screen(open: Editing, modifier: Modifier, play: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(20.dp)).background(Color(0xFF0C0D11)).clickable(
        enabled = !open.player.failed, onClickLabel = "Toggle playback", onClick = play), contentAlignment = Alignment.Center) {
        val ratio = open.film.width.toFloat() / open.film.height
        val player = open.player
        if (!player.failed) AndroidView(factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var attached: Surface? = null
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
                        attached = Surface(texture).also(player::attach)
                    }
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        attached?.let { player.detach(it); it.release() }
                        attached = null
                        return true
                    }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        }, modifier = Modifier.aspectRatio(ratio))
        if (player.failed || !player.drawn) {
            val bitmap = open.poster
            if (bitmap != null) Image(bitmap.asImageBitmap(), "Current frame", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else if (!player.failed) CircularProgressIndicator(color = Color.White)
            else Icon(Icons.Outlined.VideocamOff, "No preview available", tint = Color.White)
        }
    }
}

@Composable
private fun Timeline(open: Editing) {
    val desk = open.desk
    val trim = desk.tool == VideoTool.Trim
    val duration = (desk.lengthUs - desk.firstUs).coerceAtLeast(1)
    fun fraction(us: Long) = ((us - desk.firstUs).toFloat() / duration).coerceIn(0f, 1f)
    fun position(f: Float) = desk.firstUs + (duration * f.coerceIn(0f, 1f).toDouble()).roundToLong()
    val c = MaterialTheme.colorScheme
    val rail = Color(0xFFFFAC4E)
    val touch = LocalHapticFeedback.current
    LaunchedEffect(desk, touch) {
        var previous: Pair<Marker, Long>? = null
        snapshotFlow {
            desk.held?.let { mark ->
                val position = desk.time(mark)
                // Start follows real sync samples. Scrubbing ticks once per visible division.
                mark to if (mark == Marker.Start) position else ((position - desk.firstUs) * 30 / duration)
            }
        }.collect { now ->
            if (now != null && now.first == previous?.first && previous != now)
                touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
            previous = now
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(13.dp))
        .background(c.surfaceContainerHighest).semantics {
            val marker = desk.marker
            val now = desk.time(marker)
            contentDescription = when (marker) {
                Marker.Start -> "Clip start"
                Marker.End -> "Clip end"
                Marker.Head -> "Current frame"
            }
            stateDescription = Clock.spoken(now)
            progressBarRangeInfo = ProgressBarRangeInfo(fraction(now), 0f..1f)
            setProgress { value -> open.player.pause(); desk.reach(marker, position(value)); true }
        }
        .pointerInput(open) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val width = size.width.toFloat().coerceAtLeast(1f)
                val x = down.position.x
                val from = abs(x - fraction(desk.startUs) * width)
                val to = abs(x - fraction(desk.endUs) * width)
                val nearest = when {
                    !trim || minOf(from, to) > 26.dp.toPx() -> Marker.Head
                    abs(from - to) < 5.dp.toPx() -> desk.marker
                    from < to -> Marker.Start
                    else -> Marker.End
                }
                down.consume()
                open.player.pause()
                desk.grab(nearest)
                if (nearest != Marker.Head) touch.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                val holdOffset = if (nearest == Marker.Head) 0f else x / width - fraction(desk.time(nearest))
                try {
                    if (nearest == Marker.Head) desk.drag(position(x / width))
                    drag(down.id) { point ->
                        point.consume()
                        desk.drag(position(point.position.x / width - holdOffset))
                    }
                } finally { desk.letGo() }
            }
        }) {
        val count = (maxWidth / 38.dp).toInt().coerceIn(6, 18)
        val edge = stripDecodeEdge(open.film.width, open.film.height, (constraints.maxWidth + count - 1) / count,
            constraints.maxHeight)
        LaunchedEffect(open, count, edge) { open.fill(count, edge, edge) }
        Row(Modifier.fillMaxSize()) {
            for (index in 0 until count) {
                val tile = open.tiles.getOrNull(index)
                val cell = Modifier.weight(1f).fillMaxHeight()
                if (tile != null) Image(tile.asImageBitmap(), null, cell, contentScale = ContentScale.Crop)
                else Spacer(cell)
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val play = w * fraction(desk.headUs)
            if (trim) {
                val start = w * fraction(desk.startUs)
                val end = w * fraction(desk.endUs)
                val shade = Color.Black.copy(alpha = .68f)
                drawRect(shade, size = Size(start, h))
                drawRect(shade, Offset(end, 0f), Size(w-end, h))
                for (y in listOf(0f, h - 3.dp.toPx())) drawRect(rail, Offset(start, y), Size(end-start, 3.dp.toPx()))
                for (mark in listOf(Marker.Start, Marker.End)) {
                    val x = w * fraction(desk.time(mark))
                    val left = (x - 6.dp.toPx()).coerceIn(0f, (w-12.dp.toPx()).coerceAtLeast(0f))
                    drawRect(rail, Offset(left, 0f), Size(12.dp.toPx(), h))
                    val mid = left + 6.dp.toPx()
                    drawLine(Color(0xFF4E2600), Offset(mid, h*.35f), Offset(mid, h*.65f), 2.dp.toPx(), StrokeCap.Round)
                }
                if (desk.held != null && desk.held != Marker.Head) {
                    val finger = fraction(desk.fingerUs) * w
                    drawLine(rail.copy(alpha = .8f), Offset(finger, 0f), Offset(finger, h), 2.dp.toPx())
                }
            }
            drawLine(Color.Black.copy(.45f), Offset(play, 0f), Offset(play, h), 5.dp.toPx())
            drawLine(Color.White, Offset(play, 0f), Offset(play, h), 2.dp.toPx())
        }
    }
}
