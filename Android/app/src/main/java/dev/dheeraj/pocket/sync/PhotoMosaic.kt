package dev.dheeraj.pocket.sync

import android.os.Build
import android.os.PowerManager
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal fun photoCuts(layout: String,count: Int): List<Cut> = when {
    count<=0 -> emptyList()
    count==1 -> listOf(Cut(0f,0f,1f,1f))
    layout=="pair" -> listOf(Cut(0f,0f,.5f,1f),Cut(.5f,0f,.5f,1f))
    count==2 -> listOf(Cut(0f,0f,.64f,1f),Cut(.64f,0f,.36f,1f))
    layout=="grid" && count>=4 -> listOf(Cut(0f,0f,.6f,.5f),Cut(.6f,0f,.4f,.5f),
        Cut(0f,.5f,.4f,.5f),Cut(.4f,.5f,.6f,.5f))
    else -> listOf(Cut(0f,0f,.64f,1f),Cut(.64f,0f,.36f,.5f),Cut(.64f,.5f,.36f,.5f))
}

internal val PhotoGap = 2.dp

/** A motion hint for capable displays. Do not pin the entire window to a
 * refresh rate while reading a photo, playing a movie or saving power. */
@Composable
internal fun Modifier.galleryMotion(moving: Boolean): Modifier {
    if (!moving || Build.VERSION.SDK_INT < 35) return this
    val app = LocalContext.current.applicationContext
    val allow = remember(app) {
        val power = app.getSystemService(PowerManager::class.java)
        power != null && !power.isPowerSaveMode && power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE
    }
    return if (allow) preferredFrameRate(FrameRateCategory.High) else this
}

@Composable
internal fun PhotoFrames(tiles: List<MediaTile>, layout: String, sync: SiftSync, modifier: Modifier, open: (MediaTile) -> Unit) {
    val cuts = remember(layout, tiles.size) { photoCuts(layout, tiles.size) }
    FrameLayout(cuts, modifier) {
        cuts.forEachIndexed { i, cut ->
            val tile = tiles[i]
            key(tile.item.id) {
                PhotoTile(tile, sync, Modifier, large = cut.width > .5f, corner = false) { open(tile) }
            }
        }
    }
}

@Composable
internal fun MosaicRow(frame: MosaicFrame, tile: (Int) -> MediaTile?, sync: SiftSync, widthPx: Int,
                       open: (Int, String) -> Unit) {
    FrameLayout(frame.cuts, Modifier.fillMaxWidth(), frame.height) {
        frame.cuts.indices.forEach { slot ->
            val index = frame.start + slot
            val item = tile(index)
            if (item == null) Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainer))
            else key(item.item.id) {
                val cut = frame.cuts[slot]
                val side = (maxOf(cut.width, cut.height * frame.height) * widthPx).toInt()
                val edge = ((side + 63) / 64 * 64).coerceIn(192, if (slot == frame.cover) 896 else 512)
                PhotoTile(item, sync, Modifier, large = slot == frame.cover, corner = false, edge = edge) {
                    open(index, item.item.id)
                }
            }
        }
    }
}

/** Round shared boundaries once in pixels. A row pays for its bottom gutter,
 * a collection card keeps a clean outer edge. Both use the same inner cuts. */
@Composable
private fun FrameLayout(cuts: List<Cut>, modifier: Modifier, heightRatio: Float? = null, content: @Composable () -> Unit) {
    Layout(content, modifier) { children, constraints ->
        val gap = PhotoGap.roundToPx()
        val width = constraints.maxWidth
        val height = heightRatio?.let { mosaicHeight(width, gap, it) } ?: constraints.maxHeight
        val spanX = width + gap
        val spanY = if (heightRatio == null) height + gap else height
        val frames = children.mapIndexed { i, child ->
            val cut = cuts[i]
            val w = cut.right(spanX) - cut.left(spanX) - gap
            val h = cut.bottom(spanY) - cut.top(spanY) - gap
            child.measure(Constraints.fixed(w.coerceAtLeast(0), h.coerceAtLeast(0)))
        }
        layout(width, height) {
            frames.forEachIndexed { i, frame ->
                frame.placeRelative(cuts[i].left(spanX), cuts[i].top(spanY))
            }
        }
    }
}

@Composable
internal fun PhotoTile(tile: MediaTile,sync: SiftSync,modifier: Modifier,large: Boolean=false,corner: Boolean=true,
                       edge: Int = if (large) 512 else 320,open: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val video = tile.item.kind=="video"
    val label = remember(tile.item.name, video, tile.item.date, tile.saved) {
        tile.item.name + (if (video) ", video, " else ", photo, ") + photoDate(tile.item.date) +
            if (tile.saved != null) ", original saved" else ""
    }
    Box((if (corner) modifier.clip(RoundedCornerShape(6.dp)) else modifier)
        .clickable(role=Role.Button,onClickLabel="Open",onClick=open)
        .semantics { contentDescription=label }) {
        MediaPicture(tile,sync,Modifier.matchParentSize(),edge=edge)
        if (video) Icon(Icons.Outlined.PlayArrow,null,Modifier.align(Alignment.BottomStart).padding(6.dp)
            .size(if (large) 32.dp else 23.dp).background(Color.Black.copy(alpha=.58f),CircleShape)
            .padding(if (large) 6.dp else 3.dp),tint=Color.White)
        if (tile.wanted!=0) Icon(when {
            tile.wanted<0 -> Icons.Outlined.ErrorOutline
            else -> Icons.Outlined.Downloading
        },when {
            tile.wanted<0 -> "Transfer failed"
            else -> "Saving original"
        },Modifier.align(Alignment.TopEnd).padding(6.dp).size(23.dp).background(c.surface,CircleShape).padding(4.dp),tint=c.onSurface)
    }
}

/** Track around the finger midpoint, then hand the library the touched cell to
 * anchor across the column change. Single-pointer taps and scrolls pass through. */
@Composable
internal fun Modifier.pinchGridAt(
    contact: (Boolean) -> Unit = {},
    change: (Int, Offset, IntSize) -> Unit,
): Modifier {
    val touching by rememberUpdatedState(contact)
    val current by rememberUpdatedState(change)
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<Job?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var origin by remember { mutableStateOf(TransformOrigin.Center) }
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
        transformOrigin = origin
        clip = true
    }.pointerInput(Unit) {
        try {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touching(true)
                var pinching = false
                var distance = 1f
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } > 1) {
                        val point = event.calculateCentroid()
                        if (point != Offset.Unspecified && size.width > 0 && size.height > 0) {
                            if (!pinching) {
                                release?.cancel()
                                pinching = true
                                origin = TransformOrigin(point.x / size.width, point.y / size.height)
                            }
                            distance *= event.calculateZoom()
                            scale = 1f + (distance - 1f).coerceIn(-.2f, .25f) * .55f
                            if (distance > 1.24f || distance < .8f) {
                                current(if (distance > 1f) -1 else 1, point, size)
                                distance = 1f
                                scale = 1f
                            }
                        }
                    }
                    if (pinching) event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
                touching(false)
                if (pinching && scale != 1f) release = scope.launch {
                    animate(scale, 1f, animationSpec = spring(stiffness = 750f)) { value, _ -> scale = value }
                }
            }
        } finally { touching(false) }
    }
}

@Composable
internal fun Modifier.pinchGrid(change: (Int) -> Unit) = pinchGridAt { step, _, _ -> change(step) }
