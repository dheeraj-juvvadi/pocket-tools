package dev.dheeraj.pocket.extras

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlin.math.roundToInt

internal class Stage(val canvas: IntSize, picture: Bitmap, val zoom: Float, val pan: Offset) {
    private val scale = min(canvas.width / picture.width.toFloat(), canvas.height / picture.height.toFloat()) * zoom
    val w = (picture.width * scale).coerceAtLeast(1f)
    val h = (picture.height * scale).coerceAtLeast(1f)
    val origin = Offset((canvas.width - w) / 2f, (canvas.height - h) / 2f) + pan
    fun unit(point: Offset) = Offset((point.x - origin.x) / w, (point.y - origin.y) / h)
    fun point(x: Float, y: Float) = origin + Offset(w * x, h * y)
    fun top(box: Region) = point(box.l, box.t)
    fun size(box: Region) = Size(box.width * w, box.height * h)
    fun clamp(offset: Offset): Offset {
        val x = ((w - canvas.width) / 2f).coerceAtLeast(0f)
        val y = ((h - canvas.height) / 2f).coerceAtLeast(0f)
        return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
    }
}

internal interface MarkGesture {
    fun drag(at: Offset)
    fun finish(cancelled: Boolean)
}

@Composable
internal fun MarkupSurface(
    bitmap: Bitmap, label: String, modifier: Modifier, start: (Stage, Offset) -> MarkGesture?,
    readOnly: Boolean = false,
    draw: DrawScope.(Stage) -> Unit
) {
    val picture = remember(bitmap) { bitmap.asImageBitmap() }
    var zoom by remember(bitmap) { mutableFloatStateOf(1f) }
    var pan by remember(bitmap) { mutableStateOf(Offset.Zero) }
    val begin by rememberUpdatedState(start)
    Box(modifier.clip(TileShape).background(MaterialTheme.colorScheme.surfaceContainer)) {
        Canvas(Modifier.fillMaxSize().semantics { contentDescription = label }.pointerInput(bitmap) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val initial = Stage(size, bitmap, zoom, Stage(size, bitmap, zoom, pan).clamp(pan))
                val at = initial.unit(down.position)
                var mark = if (at.x in 0f..1f && at.y in 0f..1f) begin(initial, at) else null
                var pinch = false
                var ended = false
                down.consume()
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val count = event.changes.count { it.pressed }
                        if (count == 0) {
                            ended = true
                            break
                        }
                        if (count > 1) {
                            if (!pinch) { mark?.finish(true); mark = null; pinch = true }
                            val anchor = event.calculateCentroid(useCurrent = false)
                            if (anchor.isSpecified) {
                                val next = (zoom * event.calculateZoom()).coerceIn(1f, 7f)
                                val center = Offset(size.width / 2f, size.height / 2f)
                                val moved = (pan + center - anchor) * (next / zoom) + anchor - center + event.calculatePan()
                                pan = Stage(size, bitmap, next, Offset.Zero).clamp(moved)
                                zoom = next
                            }
                        } else if (!pinch) {
                            val change = event.changes.firstOrNull { it.id == down.id && it.pressed } ?: break
                            if (readOnly && zoom > 1f)
                                pan = initial.clamp(initial.pan + change.position - down.position)
                            else mark?.drag(initial.unit(change.position))
                        }
                        event.changes.forEach { it.consume() }
                    }
                } finally { mark?.finish(!ended) }
            }
        }) {
            val viewport = IntSize(size.width.roundToInt(), size.height.roundToInt())
            val raw = Stage(viewport, bitmap, zoom, pan)
            val stage = Stage(viewport, bitmap, zoom, raw.clamp(pan))
            val x = stage.origin.x
            val y = stage.origin.y
            drawImage(picture, dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
                dstSize = IntSize(stage.w.roundToInt(), stage.h.roundToInt()), filterQuality = FilterQuality.Medium)
            clipRect(x, y, x + stage.w, y + stage.h) { draw(stage) }
        }
        if (zoom > 1.001f) {
            FilledTonalButton({ zoom = 1f; pan = Offset.Zero },
                Modifier.align(Alignment.TopEnd).padding(7.dp), shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 13.dp)) {
                Text("Fit  " + (zoom * 100).roundToInt() + "%", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

internal fun DrawScope.outline(stage: Stage, region: Region, tint: Color, all: Boolean = true) {
    val top = stage.top(region)
    val size = stage.size(region)
    drawRect(Color.Black.copy(.4f), top, size, style = Stroke(2.5.dp.toPx()))
    drawRect(tint, top, size, style = Stroke(1.5.dp.toPx()))
    for (i in 0..3) {
        if (!all && i != 3) continue
        val p = stage.point(if (i%2 == 0) region.l else region.r, if (i < 2) region.t else region.b)
        drawCircle(Color.Black.copy(.25f), 6.dp.toPx(), p)
        drawCircle(Color.White, 5.dp.toPx(), p)
        drawCircle(tint, 3.8.dp.toPx(), p)
    }
}
