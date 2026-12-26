package dev.dheeraj.pocket.sync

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** All row/offset arithmetic is independent of which thumbnails have arrived. */
internal data class MosaicPlan(val columns: Int, val count: Int, val varied: Boolean = true) {
    private val lead = if (varied) minOf(count, 1 + (columns - 2) * 2) else 0
    private val head = if (lead > 0) 1 else 0
    val rows = head + (count - lead + columns - 1) / columns
    fun feature(row: Int) = head > 0 && row == 0
    fun start(row: Int) = if (feature(row)) 0 else lead + (row - head) * columns
    fun size(row: Int) = minOf(if (feature(row)) lead else columns, count - start(row)).coerceAtLeast(0)
    fun rowOf(item: Int) = if (item < lead) 0 else head + (item - lead) / columns

    fun itemAt(row: Int, x: Float, y: Float): Int {
        if (count == 0) return 0
        val across = if (!feature(row) && rows == 1 && columns <= 4) size(row) else columns
        val col = (x * across).toInt().coerceIn(0, across - 1)
        val slot = when {
            !feature(row) -> col
            col < 2 -> 0
            else -> 1 + (col - 2) * 2 + if (y >= .5f) 1 else 0
        }
        return start(row) + slot.coerceAtMost(size(row) - 1)
    }
}

/** Fractions of the frame that holds a group of adjacent pictures. */
internal data class Cut(val x: Float,val y: Float,val width: Float,val height: Float)

internal fun photoCuts(layout: String,count: Int): List<Cut> = when {
    count<=0 -> emptyList()
    count==1 -> listOf(Cut(0f,0f,1f,1f))
    layout=="pair" -> listOf(Cut(0f,0f,.5f,1f),Cut(.5f,0f,.5f,1f))
    count==2 -> listOf(Cut(0f,0f,.64f,1f),Cut(.64f,0f,.36f,1f))
    layout=="grid" && count>=4 -> listOf(Cut(0f,0f,.6f,.5f),Cut(.6f,0f,.4f,.5f),
        Cut(0f,.5f,.4f,.5f),Cut(.4f,.5f,.6f,.5f))
    else -> listOf(Cut(0f,0f,.64f,1f),Cut(.64f,0f,.36f,.5f),Cut(.64f,.5f,.36f,.5f))
}

private val Gap = 2.dp

@Composable
internal fun PhotoFrames(tiles: List<MediaTile>,layout: String,sync: SiftSync,modifier: Modifier,open: (MediaTile) -> Unit) {
    val cuts = photoCuts(layout,tiles.size)
    BoxWithConstraints(modifier) {
        cuts.forEachIndexed { i,cut ->
            val tile = tiles[i]
            // Leave a gap only on inner edges so the group keeps one clean outline.
            val right = if (cut.x+cut.width<.999f) Gap else 0.dp
            val bottom = if (cut.y+cut.height<.999f) Gap else 0.dp
            key(tile.item.id) {
                PhotoTile(tile,sync,Modifier.offset(maxWidth*cut.x,maxHeight*cut.y)
                    .size(maxWidth*cut.width-right,maxHeight*cut.height-bottom),
                    large=cut.width>.5f,corner=false) { open(tile) }
            }
        }
    }
}

@Composable
internal fun MosaicRow(plan: MosaicPlan,row: Int,tile: (Int) -> MediaTile?,sync: SiftSync,open: (Int) -> Unit) {
    val start = plan.start(row)
    val size = plan.size(row)
    val columns = plan.columns
    if (!plan.feature(row)) {
        val sparse = plan.rows == 1 && columns <= 4 && size < columns
        val ratio = when {
            !sparse -> 1f
            size == 1 -> 1.95f
            else -> 1.28f
        }
        Row(Modifier.fillMaxWidth().padding(bottom=Gap),horizontalArrangement=Arrangement.spacedBy(Gap)) {
            repeat(if (sparse) size else columns) { i ->
                if (i<size) MosaicCell(start+i,tile,sync,Modifier.weight(1f).aspectRatio(ratio),sparse && size == 1,open)
                else Spacer(Modifier.weight(1f))
            }
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom=Gap)) {
        val cell = (maxWidth-Gap*(columns-1))/columns
        val large = cell*2+Gap
        if (columns==2 || size==1) {
            MosaicCell(start,tile,sync,Modifier.fillMaxWidth().aspectRatio(1.32f),true,open)
        } else Box(Modifier.fillMaxWidth().height(large)) {
            val step = cell+Gap
            MosaicCell(start,tile,sync,Modifier.size(large),true,open)
            for (i in 1 until size) {
                // Fill each small column downwards, beside the large picture.
                val column = (i-1)/2+2
                val alone = i==size-1 && i%2==1
                MosaicCell(start+i,tile,sync,Modifier.offset(step*column,if (i%2==1) 0.dp else step)
                    .size(cell,if (alone) large else cell),false,open)
            }
        }
    }
}

@Composable
private fun MosaicCell(index: Int,tile: (Int) -> MediaTile?,sync: SiftSync,modifier: Modifier,large: Boolean,open: (Int) -> Unit) {
    val item = tile(index)
    if (item==null) Box(modifier.background(MaterialTheme.colorScheme.surfaceContainer))
    else key(item.item.id) { PhotoTile(item,sync,modifier,large,corner=false) { open(index) } }
}

@Composable
internal fun PhotoTile(tile: MediaTile,sync: SiftSync,modifier: Modifier,large: Boolean=false,corner: Boolean=true,open: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val video = tile.item.kind=="video"
    val label = remember(tile.item.name, video, tile.item.date, tile.saved) {
        tile.item.name + (if (video) ", video, " else ", photo, ") + photoDate(tile.item.date) +
            if (tile.saved != null) ", original saved" else ""
    }
    Box((if (corner) modifier.clip(RoundedCornerShape(6.dp)) else modifier)
        .clickable(role=Role.Button,onClickLabel="Open",onClick=open)
        .semantics { contentDescription=label }) {
        MediaPicture(tile,sync,Modifier.matchParentSize(),edge=if (large) 900 else 460)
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
internal fun Modifier.pinchGridAt(change: (Int, Offset, IntSize) -> Unit): Modifier {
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
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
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
            if (pinching && scale != 1f) release = scope.launch {
                animate(scale, 1f, animationSpec = spring(stiffness = 750f)) { value, _ -> scale = value }
            }
        }
    }
}

@Composable
internal fun Modifier.pinchGrid(change: (Int) -> Unit) = pinchGridAt { step, _, _ -> change(step) }
