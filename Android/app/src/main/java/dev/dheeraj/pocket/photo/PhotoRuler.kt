package dev.dheeraj.pocket.photo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.ui.PocketButton
import kotlin.math.abs
import kotlin.math.roundToInt

/** The slider keeps Material's keyboard, touch and accessibility implementation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoRuler(
    label: String, value: Int, formatted: String,
    first: Int, last: Int, neutral: Int, step: Int,
    onChange: (Int, Boolean) -> Unit, onFinish: () -> Unit,
    quality: Boolean = false
) {
    val colours = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val active = value != neutral
    val span = last - first
    val count = span / step
    val marks = when (count) {
        120 -> 60 // 0.1 EV
        900 -> 90 // 1 degree
        100 -> 50
        else -> 40
    }
    val majorInterval = if (count == 120) 10 else 5
    val centre = (neutral - first).toFloat() / span
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { onChange((value - step).coerceAtLeast(first), false) },
                enabled = value > first
            ) { Icon(Icons.Outlined.Remove, "Decrease $label") }
            Row(
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = active, onClickLabel = "Reset $label") { onChange(neutral, false) },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
            ) {
                if (active) Spacer(Modifier.width(23.dp))
                Text(
                    formatted, maxLines = 1, color = colours.onSurface,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 23.sp, lineHeight = 28.sp, fontFeatureSettings = "tnum", letterSpacing = (-.45).sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
                if (active) Icon(Icons.Outlined.SettingsBackupRestore, null,
                    Modifier.padding(start = 8.dp).size(15.dp), tint = colours.onSurfaceVariant)
            }
            IconButton(
                onClick = { onChange((value + step).coerceAtMost(last), false) },
                enabled = value < last
            ) { Icon(Icons.Outlined.Add, "Increase $label") }
        }
        Slider(
            value = value.toFloat(), valueRange = first.toFloat()..last.toFloat(),
            steps = count - 1,
            onValueChange = { raw ->
                val next = ((raw / step).roundToInt() * step).coerceIn(first, last)
                if (next != value) {
                    if ((next == neutral || (value - neutral) * (next - neutral) < 0)) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    onChange(next, true)
                }
            },
            onValueChangeFinished = onFinish,
            modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
                contentDescription = label
                stateDescription = formatted
            },
            thumb = {
                if (quality) PocketButton(Modifier.size(36.dp))
                else Canvas(Modifier.width(28.dp).height(40.dp)) {
                    val x = center.x
                    val top = 2.dp.toPx()
                    val bottom = size.height - top
                    drawLine(colours.background, Offset(x, top), Offset(x, bottom), 7.dp.toPx())
                    drawLine(colours.primary, Offset(x, top), Offset(x, bottom), 2.dp.toPx())
                    val notch = Path().apply {
                        moveTo(x - 4.dp.toPx(), top)
                        lineTo(x + 4.dp.toPx(), top)
                        lineTo(x, top + 5.dp.toPx())
                        close()
                    }
                    drawPath(notch, colours.primary)
                }
            },
            track = {
                Canvas(Modifier.fillMaxWidth().height(34.dp)) {
                    val level = (value - first).toFloat() / span
                    if (quality) {
                        drawLine(colours.outlineVariant, Offset(0f, center.y), Offset(size.width, center.y),
                            3.dp.toPx(), cap = StrokeCap.Round)
                        drawLine(colours.primary, Offset(0f, center.y), Offset(size.width * level, center.y),
                            3.dp.toPx(), cap = StrokeCap.Round)
                    }
                    for (i in 0..marks) {
                        val p = i.toFloat() / marks
                        val major = i % majorInterval == 0
                        val selected = if (quality) p <= level else p in minOf(level, centre)..maxOf(level, centre) && active
                        val colour = when {
                            selected -> colours.primary.copy(alpha = .86f)
                            abs(p - centre) < .001f -> colours.onSurface
                            major -> colours.onSurfaceVariant
                            else -> colours.outline
                        }
                        val half = (if (quality) {
                            if (major) 7.dp else 3.dp
                        } else if (major) 10.dp else 5.dp).toPx()
                        val x = size.width * p
                        drawLine(colour, Offset(x, center.y - half), Offset(x, center.y + half),
                            if (major) 1.5.dp.toPx() else 1.dp.toPx())
                    }
                }
            }
        )
    }
}

@Composable
internal fun CurveControl(editor: PhotoSession) {
    val colours = MaterialTheme.colorScheme
    val nodes = editor.recipe.grade.curve
    val curve = remember(nodes) { curveLut(nodes) }
    var index by remember { mutableIntStateOf(2) }
    fun move(i: Int, value: Int, drag: Boolean) {
        editor.grade(editor.recipe.grade.point(i, value), drag)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Canvas(
            Modifier.weight(1f).height(140.dp)
                .semantics {
                    contentDescription = "Tone curve, input ${linearCurve[index]}"
                    progressBarRangeInfo = ProgressBarRangeInfo(nodes[index].toFloat(), 0f..255f, 254)
                    setProgress { value -> move(index, value.roundToInt(), false); true }
                    customActions = listOf(
                        CustomAccessibilityAction("Previous point") { index = (index + 4) % 5; true },
                        CustomAccessibilityAction("Next point") { index = (index + 1) % 5; true },
                        CustomAccessibilityAction("Reset point") { move(index, linearCurve[index], false); true }
                    )
                }
                .pointerInput(editor) {
                    val inset = 10.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val width = (size.width - 2 * inset).coerceAtLeast(1f)
                        val height = (size.height - 2 * inset).coerceAtLeast(1f)
                        index = (((down.position.x - inset) / width) * 4f).roundToInt().coerceIn(0, 4)
                        var moved = false
                        try {
                            do {
                                val event = awaitPointerEvent()
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (pointer.pressed && abs(pointer.position.y - down.position.y) > 1f) {
                                    val level = (255 * (1f - (pointer.position.y - inset) / height)).roundToInt()
                                    moved = true
                                    move(index, level, true)
                                }
                                pointer.consume()
                            } while (pointer.pressed)
                        } finally {
                            if (moved) editor.commit()
                        }
                    }
                }
        ) {
            val inset = 10.dp.toPx()
            val w = size.width - 2 * inset
            val h = size.height - 2 * inset
            fun spot(x: Int, y: Float) = Offset(inset + x / 255f * w, inset + (1 - y / 255f) * h)
            for (i in linearCurve) {
                drawLine(colours.outline.copy(.4f), spot(i, 0f), spot(i, 255f))
                drawLine(colours.outline.copy(.4f), spot(0, i.toFloat()), spot(255, i.toFloat()))
            }
            drawLine(colours.outline.copy(.62f), spot(0, 0f), spot(255, 255f))
            val path = Path()
            curve.forEachIndexed { i, value ->
                val p = spot(i, value)
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            drawPath(path, colours.onSurface, style = Stroke(1.6.dp.toPx()))
            nodes.forEachIndexed { i, value ->
                val p = spot(linearCurve[i], value.toFloat())
                drawCircle(colours.surface, 7.dp.toPx(), p)
                drawCircle(if (i == index) colours.primary else colours.onSurface, 5.dp.toPx(), p)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Input ${linearCurve[index]}", color = colours.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            Text(nodes[index].toString(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            IconButton(
                onClick = { editor.grade(editor.recipe.grade.copy(curve = linearCurve)) },
                enabled = nodes != linearCurve
            ) { Icon(Icons.Outlined.SettingsBackupRestore, "Reset curve") }
        }
    }
}
