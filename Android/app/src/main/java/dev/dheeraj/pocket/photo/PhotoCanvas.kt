package dev.dheeraj.pocket.photo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun fit(size: Size, ratio: Float): Rect {
    val width = min(size.width, size.height * ratio)
    val height = width / ratio
    val left = (size.width - width) / 2
    val top = (size.height - height) / 2
    return Rect(left, top, left + width, top + height)
}

private fun Rect.cut(c: Cut) = Rect(
    left + width * c.left, top + height * c.top,
    left + width * c.right, top + height * c.bottom
)

private fun DrawScope.drawCut(image: Rect, selection: Rect) {
    val shade = Color.Black.copy(alpha = .59f)
    val edge = Color.White.copy(alpha = .94f)
    val grid = Color.White.copy(alpha = .52f)
    val shadow = Color.Black.copy(alpha = .42f)
    fun darken(l: Float, t: Float, r: Float, b: Float) {
        if (r > l && b > t) drawRect(shade, Offset(l, t), Size(r - l, b - t))
    }
    val (l, t, r, b) = selection
    darken(image.left, image.top, image.right, t)
    darken(image.left, b, image.right, image.bottom)
    darken(image.left, t, l, b)
    darken(r, t, image.right, b)
    for (i in 1..2) {
        val midX = l + i * selection.width / 3
        val midY = t + i * selection.height / 3
        drawLine(grid, Offset(midX, t), Offset(midX, b), .75.dp.toPx())
        drawLine(grid, Offset(l, midY), Offset(r, midY), .75.dp.toPx())
    }
    drawRect(shadow, selection.topLeft, selection.size, style = Stroke(2.dp.toPx()))
    drawRect(edge, selection.topLeft, selection.size, style = Stroke(1.dp.toPx()))
    val length = min(17.dp.toPx(), min(selection.width, selection.height) / 3)
    for (x in listOf(l, r)) for (y in listOf(t, b)) {
        val dx = if (x == l) length else -length
        val dy = if (y == t) length else -length
        val path = Path().apply { moveTo(x + dx, y); lineTo(x, y); lineTo(x, y + dy) }
        drawPath(path, shadow, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
        drawPath(path, edge, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun CropOverlay(editor: PhotoSession, ratio: Float) {
    val cut = editor.recipe.frame.cut
    Canvas(
        Modifier.fillMaxSize()
            .semantics {
                contentDescription = "Crop frame. Drag an edge to resize or the centre to move."
                stateDescription = editor.outputSize?.label.orEmpty()
                fun adjust(next: Cut): Boolean {
                    if (next == cut) return false
                    editor.frame(editor.recipe.frame.copy(cut = next))
                    return true
                }
                customActions = listOf(
                    CustomAccessibilityAction("Make crop smaller") { adjust(cut.scaled(.9f)) },
                    CustomAccessibilityAction("Make crop larger") { adjust(cut.scaled(1.1f)) },
                    CustomAccessibilityAction("Move left") { adjust(cut.shifted(-.05f, 0f)) },
                    CustomAccessibilityAction("Move right") { adjust(cut.shifted(.05f, 0f)) },
                    CustomAccessibilityAction("Move up") { adjust(cut.shifted(0f, -.05f)) },
                    CustomAccessibilityAction("Move down") { adjust(cut.shifted(0f, .05f)) }
                )
            }
            .pointerInput(editor, ratio) {
                val slop = 24.dp.toPx()
                awaitEachGesture {
                    val first = awaitFirstDown()
                    val window = fit(size.toSize(), ratio)
                    if (window.width <= 0 || window.height <= 0) return@awaitEachGesture
                    val selected = window.cut(editor.recipe.frame.cut)
                    if (!selected.inflate(slop).contains(first.position)) return@awaitEachGesture
                    fun side(at: Float, lower: Float, upper: Float): Int {
                        val limit = min(slop, (upper - lower) * .36f)
                        return when {
                            at < lower + limit -> -1
                            at > upper - limit -> 1
                            else -> 0
                        }
                    }
                    val x = side(first.position.x, selected.left, selected.right)
                    val y = side(first.position.y, selected.top, selected.bottom)
                    var changed = false
                    var pinch = false
                    try {
                        do {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            if (fingers >= 2) pinch = true
                            val frame = editor.recipe.frame
                            val pan = event.calculatePan()
                            val deltaX = pan.x / window.width
                            val deltaY = pan.y / window.height
                            val next = when {
                                fingers >= 2 -> frame.cut.scaled(event.calculateZoom()).shifted(deltaX, deltaY)
                                fingers == 1 && !pinch -> frame.cut.drag(
                                    x, y, deltaX, deltaY, frame.aspect != Aspect.Free
                                )
                                else -> frame.cut
                            }
                            if (frame.cut != next) {
                                changed = true
                                editor.frame(frame.copy(cut = next), draft = true)
                            }
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        if (changed) editor.commit()
                    }
                }
            }
    ) {
        val image = fit(size, ratio)
        drawCut(image, image.cut(cut))
    }
}


/** Place the divider in the photo's own coordinates so letterboxing never creates a dead zone. */
@Composable
private fun Comparison(before: android.graphics.Bitmap, ratio: Float) {
    var split by remember { mutableFloatStateOf(.5f) }
    val photo = remember(before) { before.asImageBitmap() }
    val white = Color.White
    val shade = Color.Black.copy(alpha = .68f)
    val marker = RoundedCornerShape(9.dp)
    Box(
        Modifier.fillMaxSize()
            .semantics {
                contentDescription = "Compare adjustments"
                stateDescription = "${(split * 100).roundToInt()} percent original"
                progressBarRangeInfo = ProgressBarRangeInfo(split, 0f..1f)
                setProgress { split = it.coerceIn(0f, 1f); true }
                customActions = listOf(
                    CustomAccessibilityAction("Show more before") { split = (split + .1f).coerceAtMost(1f); true },
                    CustomAccessibilityAction("Show more after") { split = (split - .1f).coerceAtLeast(0f); true }
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val rect = fit(size.toSize(), ratio)
                    if (rect.width <= 0f) return@awaitEachGesture
                    val start = split
                    val grab = abs(rect.left + split * rect.width - down.position.x) <= 26.dp.toPx()
                    fun level(x: Float) = if (grab) start + (x - down.position.x) / rect.width
                        else (x - rect.left) / rect.width
                    split = level(down.position.x).coerceIn(0f, 1f)
                    do {
                        val event = awaitPointerEvent()
                        val point = event.changes.firstOrNull { it.id == down.id } ?: break
                        split = level(point.position.x).coerceIn(0f, 1f)
                        point.consume()
                    } while (point.pressed)
                }
            }
    ) {
        Image(
            photo, null, contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().drawWithContent {
                val rect = fit(size, ratio)
                val x = rect.left + split * rect.width
                clipRect(right = x) { this@drawWithContent.drawContent() }
                val top = Offset(x, rect.top)
                val bottom = Offset(x, rect.bottom)
                drawLine(shade, top, bottom, 3.dp.toPx())
                drawLine(white, top, bottom, 1.5.dp.toPx())
                val inset = min(18.dp.toPx(), size.width / 2f)
                val handle = Offset(x.coerceIn(inset, size.width - inset), rect.center.y)
                drawCircle(shade, 18.dp.toPx(), handle)
                drawCircle(white, 17.dp.toPx(), handle, style = Stroke(1.25.dp.toPx()))
                for (direction in listOf(-1, 1)) {
                    val edge = handle + Offset(direction * 8.dp.toPx(), 0f)
                    for (vertical in listOf(-1, 1)) {
                        val point = handle + Offset(direction * 4.dp.toPx(), vertical * 4.dp.toPx())
                        drawLine(white, edge, point, 1.75.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
            }
        )
        for ((title, location) in listOf("Before" to Alignment.TopStart, "After" to Alignment.TopEnd)) {
            Text(title, Modifier.align(location).padding(12.dp).background(shade, marker)
                .padding(horizontal = 10.dp, vertical = 6.dp), color = white,
                style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun PhotoCanvas(editor: PhotoSession, modifier: Modifier) {
    val preview = editor.preview ?: return
    val cropping = editor.tool == PhotoTool.Crop && !editor.focused
    val comparing = editor.before && !cropping && !editor.focused
    val direct = !cropping && !comparing
    var holding by remember(editor.source, direct) { mutableStateOf(false) }
    var zoom by remember(editor.source, direct, editor.focused) { mutableFloatStateOf(1f) }
    var translation by remember(editor.source, direct, editor.focused) { mutableStateOf(Offset.Zero) }
    val bitmap = if (holding) preview.before else preview.image
    val ratio = bitmap.width.toFloat() / bitmap.height
    val activeRatio by rememberUpdatedState(ratio)
    val matte = if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF101012) else Color(0xFFF1F1F2)

    fun transform(size: Size, focus: Offset, pan: Offset, nextZoom: Float) {
        val bounds = fit(size, activeRatio)
        val pivot = focus - bounds.center
        val proposed = pivot - (pivot - translation) * (nextZoom / zoom) + pan
        val maxX = max(0f, (bounds.width * nextZoom - size.width) / 2)
        val maxY = max(0f, (bounds.height * nextZoom - size.height) / 2)
        translation = Offset(proposed.x.coerceIn(-maxX, maxX), proposed.y.coerceIn(-maxY, maxY))
        zoom = nextZoom
    }

    Box(modifier.background(matte).clipToBounds()) {
        val gestures = if (!direct) Modifier.padding(if (cropping) 12.dp else 0.dp) else Modifier
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction(if (zoom == 1f) "Zoom in" else "Fit photo") {
                        zoom = if (zoom == 1f) 2.5f else 1f
                        translation = Offset.Zero
                        true
                    },
                    CustomAccessibilityAction(if (editor.focused) "Show tools" else "Full-screen preview") {
                        editor.setFocus(!editor.focused)
                        true
                    }
                )
            }
            .pointerInput(editor, editor.focused) {
                var held = false
                detectTapGestures(
                    onTap = { if (!held) editor.setFocus(!editor.focused) },
                    onDoubleTap = { at ->
                        transform(size.toSize(), at, Offset.Zero, if (zoom > 1f) 1f else 2.5f)
                    },
                    onPress = {
                        held = false
                        coroutineScope {
                            val peek = launch {
                                delay(210)
                                held = true
                                holding = true
                            }
                            try { tryAwaitRelease() } finally { peek.cancel(); holding = false }
                        }
                    }
                )
            }
            .pointerInput(editor, editor.focused) {
                detectTransformGestures { centroid, pan, scale, _ ->
                    transform(size.toSize(), centroid, pan, (zoom * scale).coerceIn(1f, 8f))
                }
            }
        Box(Modifier.fillMaxSize().then(gestures)) {
            Image(
                bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                contentDescription = if (holding) "Before adjustments" else "Photo preview. Pinch to zoom, hold to compare.",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    translationX = translation.x
                    translationY = translation.y
                }
            )
            if (cropping) CropOverlay(editor, ratio)
            if (comparing) Comparison(preview.before, ratio)
        }
        if (editor.focused) {
            IconButton(onClick = { editor.setFocus(false) }, modifier = Modifier.align(Alignment.TopEnd)
                .padding(12.dp).background(Color.Black.copy(.68f), RoundedCornerShape(50))) {
                Icon(Icons.Outlined.FullscreenExit, "Show editing tools", tint = Color.White)
            }
        }
        if (holding || zoom > 1.01f) {
            Box(Modifier.align(Alignment.TopStart).padding(8.dp).heightIn(min = 48.dp)
                .clickable(enabled = !holding, onClickLabel = "Fit photo") {
                    zoom = 1f
                    translation = Offset.Zero
                }, contentAlignment = Alignment.Center) {
                Text(
                    if (holding) "Before" else String.format(Locale.US, "%.1f×", zoom),
                    modifier = Modifier.background(Color.Black.copy(alpha = .74f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    color = Color.White, style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
internal fun LiveHistogram(histogram: Histogram, modifier: Modifier = Modifier) {
    val channels = remember(histogram) {
        val arrays = listOf(histogram.red, histogram.green, histogram.blue)
        val bins = arrays.map { data -> FloatArray(64) { i ->
            val x = 4 * i
            sqrt((data[x] + data[x + 1] + data[x + 2] + data[x + 3]).toFloat())
        } }
        val maxHeight = bins.maxOf { it.max() }.coerceAtLeast(1f)
        bins.forEach { data -> for (i in data.indices) data[i] /= maxHeight }
        bins
    }
    Canvas(modifier.size(84.dp, 28.dp).semantics { contentDescription = "Red, green and blue histogram" }) {
        val tints = listOf(Color(0xFFFF766E), Color(0xFF79DF9B), Color(0xFF77AAFF))
        channels.forEachIndexed { channel, bins ->
            val path = Path().apply {
                for (i in bins.indices) {
                    val x = size.width * i / bins.lastIndex.toFloat()
                    val y = size.height * (1f - bins[i])
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
            drawPath(path, tints[channel].copy(alpha = .86f), style = Stroke(.9.dp.toPx()))
            path.lineTo(size.width, size.height)
            path.lineTo(0f, size.height)
            path.close()
            drawPath(path, tints[channel].copy(alpha = .28f))
        }
    }
}
