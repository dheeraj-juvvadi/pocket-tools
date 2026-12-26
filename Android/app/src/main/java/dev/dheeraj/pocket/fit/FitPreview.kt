package dev.dheeraj.pocket.fit

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import dev.dheeraj.pocket.photo.Dimensions
import kotlin.math.min
import kotlin.math.roundToInt

private fun bounds(area: Size, ratio: Float): Rect {
    val w = min(area.width, area.height * ratio)
    val h = w / ratio
    return Rect((area.width - w) / 2f, (area.height - h) / 2f, (area.width + w) / 2f, (area.height + h) / 2f)
}

private fun Modifier.dragCrop(session: FitSession, source: Dimensions, pixels: Dimensions): Modifier {
    val xPan = source.ratio > pixels.ratio
    val yPan = source.ratio < pixels.ratio
    return semantics {
        customActions = buildList {
            if (xPan) {
                add(CustomAccessibilityAction("Move crop left") { session.moveCrop(-.1f, 0f, false); true })
                add(CustomAccessibilityAction("Move crop right") { session.moveCrop(.1f, 0f, false); true })
            }
            if (yPan) {
                add(CustomAccessibilityAction("Move crop up") { session.moveCrop(0f, -.1f, false); true })
                add(CustomAccessibilityAction("Move crop down") { session.moveCrop(0f, .1f, false); true })
            }
        }
    }.pointerInput(session, source, pixels) {
        detectDragGestures(
            onDragCancel = session::finishDrag, onDragEnd = session::finishDrag
        ) { change, delta ->
            val spec = session.draft.spec() ?: return@detectDragGestures
            val photo = placement(source, pixels, spec)
            val scale = bounds(size.toSize(), pixels.ratio).width / pixels.w
            val extraX = (photo.width - pixels.w) * scale
            val extraY = (photo.height - pixels.h) * scale
            val dx = if (extraX > 1) -delta.x / extraX else 0f
            val dy = if (extraY > 1) -delta.y / extraY else 0f
            change.consume()
            session.moveCrop(dx, dy, dragging = true)
        }
    }
}

/** The measured JPEG is shown as soon as it exists. While dragging, draw the pending crop directly. */
@Composable
private fun PhotoProof(session: FitSession, original: Boolean, compare: () -> Unit, modifier: Modifier) {
    val input = session.input ?: return
    val source = input.photo
    val spec = session.draft.spec()
    val result = session.output
    val pixels = if (original) source.size else result?.encoded?.size ?: spec?.fixed ?: source.size
    val showPending = !original && result == null && spec?.fixed != null
    val raster = if (original || result == null) source.preview else result.preview
    val bitmap = remember(raster) { raster.asImageBitmap() }
    val pan = if (!original && spec?.crop == true) Modifier.dragCrop(session, source.size, pixels) else Modifier
    val label = if (original) "Show JPEG copy" else "Show original"
    Box(
        modifier.clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(pan)
            .clickable(enabled = result != null || original, role = Role.Button, onClickLabel = label, onClick = compare)
            .semantics { contentDescription = if (original) "Original photo" else "JPEG preview" }
    ) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val rect = bounds(size, pixels.ratio)
            val draw = if (showPending) placement(source.size, pixels, spec) else
                Placement(0f, 0f, pixels.w.toFloat(), pixels.h.toFloat())
            val scale = rect.width / pixels.w
            clipRect(rect.left, rect.top, rect.right, rect.bottom) {
                drawRect(Color.White, rect.topLeft, rect.size)
                drawImage(
                    bitmap,
                    dstOffset = IntOffset((rect.left + draw.left * scale).roundToInt(), (rect.top + draw.top * scale).roundToInt()),
                    dstSize = IntSize((draw.width * scale).roundToInt().coerceAtLeast(1),
                        (draw.height * scale).roundToInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Medium
                )
                if (showPending && spec.crop) for (i in 1..2) {
                    val x = rect.left + rect.width * i / 3
                    val y = rect.top + rect.height * i / 3
                    drawLine(Color.White.copy(.64f), Offset(x, rect.top), Offset(x, rect.bottom))
                    drawLine(Color.White.copy(.64f), Offset(rect.left, y), Offset(rect.right, y))
                }
            }
        }
        if (result != null) {
            Icon(Icons.Outlined.Compare, null, Modifier.align(Alignment.BottomEnd).padding(8.dp)
                .background(if (original) MaterialTheme.colorScheme.primary else Color.Black.copy(.66f), RoundedCornerShape(10.dp))
                .padding(6.dp).size(17.dp), tint = if (original) MaterialTheme.colorScheme.onPrimary else Color.White)
        }
    }
}

@Composable
private fun OutputFacts(session: FitSession, original: Boolean, modifier: Modifier = Modifier) {
    val input = session.input ?: return
    val output = session.output
    val colors = MaterialTheme.colorScheme
    val measured = output?.encoded?.data?.size?.toLong()
    val bytes = if (original) input.originalBytes else measured
    val dimensions = if (original) input.photo.size else output?.encoded?.size
    val heading = when {
        original -> "Original"
        session.preparing -> "Preparing JPEG"
        else -> "JPEG copy"
    }
    Column(modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(heading, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        if (bytes != null) {
            Text(displayBytes(bytes), style = MaterialTheme.typography.displayMedium.copy(
                fontSize = 29.sp, lineHeight = 34.sp, letterSpacing = (-1).sp))
            Text(exactBytes(bytes), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        when {
            dimensions != null -> Text("${dimensions.label} px", style = MaterialTheme.typography.bodyMedium)
            session.preparing -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
            else -> Text("Adjust the settings below.", style = MaterialTheme.typography.bodyMedium)
        }
        if (!original && output != null) {
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(Icons.Outlined.CheckCircle, null, Modifier.size(17.dp), tint = colors.primary)
                Text("Under " + session.draft.capLabel, style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
        } else if (original) {
            Text("Tap to see the copy", style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }
    }
}

@Composable
internal fun FitPreview(session: FitSession, sidePanel: Boolean) {
    val input = session.input ?: return
    var original by remember(input, session.draft) { mutableStateOf(false) }
    val entry = remember(input) { Animatable(0f) }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(input) { entry.animateTo(1f, tween(200, easing = CubicBezierEasing(.23f, 1f, .32f, 1f))) }
    Column(Modifier.fillMaxWidth().graphicsLayer { alpha = entry.value; translationY = (1f - entry.value) * 8.dp.toPx() }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = sidePanel || maxWidth < 298.dp * LocalDensity.current.fontScale
            val width = (maxWidth * .41f).coerceIn(116.dp, 180.dp)
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    PhotoProof(session, original, { original = !original }, Modifier.fillMaxWidth()
                        .height(if (sidePanel) 242.dp else 158.dp))
                    OutputFacts(session, original)
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    PhotoProof(session, original, { original = !original }, Modifier.size(width, 166.dp))
                    OutputFacts(session, original, Modifier.weight(1f))
                }
            }
        }
        val fileSize = input.originalBytes?.let { displayBytes(it) + "   ·   " }.orEmpty()
        val stem = input.photo.name.substringBeforeLast('.')
        val numbered = stem.length >= 7 && stem.all(Char::isDigit)
        Text(if (numbered) "Original photo" else input.photo.name, style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 14.dp))
        val prefix = if (numbered) "" else "Original   ·   "
        Text("$prefix$fileSize${input.photo.size.label} px", style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant)
    }
}
