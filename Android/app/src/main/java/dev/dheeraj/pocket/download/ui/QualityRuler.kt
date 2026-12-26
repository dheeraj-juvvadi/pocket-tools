package dev.dheeraj.pocket.download.ui

import android.os.Build
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Only the draw pass reads the fractional position. Compose receives one change per crossed stop. */
private class Needle(initial: Int, val last: Int, val scope: CoroutineScope) {
    var position by mutableFloatStateOf(initial.toFloat())
        private set
    var selected = initial
    var dragging = false
    private var release: Job? = null

    fun track(value: Float) {
        if (!dragging) release?.cancel()
        dragging = true
        position = value.coerceIn(0f, last.toFloat())
    }

    fun stop() {
        release?.cancel()
    }

    fun settle() {
        dragging = false
        release?.cancel()
        val target = selected.toFloat()
        if (position == target) return
        release = scope.launch {
            animate(position, target, animationSpec = spring(dampingRatio = .86f, stiffness = 850f)) { value, _ ->
                position = value.coerceIn(0f, last.toFloat())
            }
        }
    }
}

// The scale spans a 0.49 radian sector of a circle, in a 410 by 119 design frame.
private const val HALF_ANGLE = .245f
private fun angle(index: Float, last: Int) = (index * 2f / last - 1f) * HALF_ANGLE

internal fun rulerPosition(x: Float, width: Float, last: Int, rtl: Boolean): Float {
    val horizontal = (x / width.coerceAtLeast(1f) - .5f) * 410f
    val radians = asin((horizontal / 724f).coerceIn(-1f, 1f))
    val fraction = (radians / (2f * HALF_ANGLE) + .5f).coerceIn(0f, 1f)
    return (if (rtl) 1f - fraction else fraction) * last
}

@Composable
internal fun QualityRuler(
    choices: List<QualityChoice>, index: Int, onChoose: (Int) -> Unit, modifier: Modifier = Modifier,
) {
    if (choices.size < 2) return
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scope = rememberCoroutineScope()
    val needle = remember(choices) { Needle(index, choices.lastIndex, scope) }
    DisposableEffect(needle) { onDispose(needle::stop) }
    val callback by rememberUpdatedState(onChoose)
    val feedback = LocalHapticFeedback.current
    val select = remember(needle, feedback) {
        { stop: Int ->
            val next = stop.coerceIn(0, needle.last)
            if (next != needle.selected) {
                needle.selected = next
                feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
                callback(next)
                if (!needle.dragging) needle.settle()
            }
        }
    }
    LaunchedEffect(index, needle) {
        if (!needle.dragging && index != needle.selected) {
            needle.selected = index
            needle.settle()
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val space = maxWidth * .79f / choices.lastIndex
        val compact = space < 48.dp * scale
        val width = if (compact) 72.dp * scale else minOf(74.dp * scale, space)
        val current = choices[index]
        var focused by remember { mutableStateOf(false) }
        val frameWidth = maxWidth
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier.fillMaxWidth().height(if (compact) 80.dp else 119.dp)
                    .rulerScale(needle, focused, rtl)
                    .semantics {
                        contentDescription = "Quality"
                        stateDescription = "${current.spoken}, ${index + 1} of ${choices.size}"
                        progressBarRangeInfo = ProgressBarRangeInfo(
                            index.toFloat(), 0f..choices.lastIndex.toFloat(), choices.size - 2
                        )
                        setProgress { value ->
                            if (!value.isFinite()) return@setProgress false
                            val target = value.roundToInt().coerceIn(0, choices.lastIndex)
                            if (target == needle.selected) false else {
                                select(target)
                                true
                            }
                        }
                    }
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        val next = when (event.key) {
                            Key.DirectionLeft -> needle.selected + if (rtl) 1 else -1
                            Key.DirectionRight -> needle.selected + if (rtl) -1 else 1
                            Key.DirectionUp -> needle.selected + 1
                            Key.DirectionDown -> needle.selected - 1
                            Key.MoveHome -> 0
                            Key.MoveEnd -> needle.last
                            else -> return@onPreviewKeyEvent false
                        }
                        if (event.type == KeyEventType.KeyDown) select(next)
                        true
                    }
                    .focusable()
                    .pointerInput(needle, rtl) {
                        detectTapGestures { tap ->
                            val target = rulerPosition(tap.x, size.width.toFloat(), needle.last, rtl)
                            select(target.roundToInt())
                        }
                    }
                    .pointerInput(needle, rtl) {
                        fun move(x: Float) {
                            val stop = rulerPosition(x, size.width.toFloat(), needle.last, rtl)
                            needle.track(stop)
                            select(stop.roundToInt())
                        }
                        detectHorizontalDragGestures(
                            onDragStart = { move(it.x) },
                            onDragEnd = needle::settle,
                            onDragCancel = needle::settle,
                        ) { change, _ -> move(change.position.x) }
                    }
            ) {
                if (!compact) {
                    choices.forEachIndexed { i, choice ->
                        val radians = angle(i.toFloat(), choices.lastIndex)
                        val origin = frameWidth * ((205f + sin(radians) * 680f) / 410f)
                        val y = (752f - cos(radians) * 680f).dp
                        StopLabel(
                            choice, i == index,
                            Modifier.offset(x = origin - width / 2, y = y - 24.dp).width(width)
                        ) { select(i) }
                    }
                }
            }
            if (compact) {
                val list = rememberLazyListState()
                LaunchedEffect(index, width) {
                    val visible = list.layoutInfo.visibleItemsInfo
                    if (visible.none { it.index == index && it.offset >= 0 &&
                            it.offset + it.size <= list.layoutInfo.viewportEndOffset }) {
                        list.scrollToItem((index - 1).coerceAtLeast(0))
                    }
                }
                LazyRow(
                    Modifier.fillMaxWidth().selectableGroup(), state = list,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    items(choices.size) { i ->
                        StopLabel(choices[i], i == index, Modifier.width(width)) { select(i) }
                    }
                }
            }
        }
    }
}

@Composable
private fun StopLabel(choice: QualityChoice, selected: Boolean, modifier: Modifier, jump: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .selectable(selected, role = Role.RadioButton, onClick = jump)
            .semantics { contentDescription = choice.spoken },
        contentAlignment = Alignment.Center
    ) {
        Text(
            choice.label, Modifier.clearAndSetSemantics {}, maxLines = 1,
            style = (if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium)
                .copy(fontFeatureSettings = "pnum"),
            autoSize = TextAutoSize.StepBased(11.sp, 13.sp),
            color = if (selected) colors.primary else colors.onSurfaceVariant
        )
    }
}

@Composable
private fun Modifier.rulerScale(needle: Needle, focused: Boolean, rtl: Boolean): Modifier {
    val colors = MaterialTheme.colorScheme
    return drawWithCache {
        val pivot = Offset(205.dp.toPx(), 752.dp.toPx())
        val radius = 732.dp.toPx()
        val horizontal = size.width / 410.dp.toPx()
        val divisions = (25f / needle.last).roundToInt().coerceAtLeast(1) * 2
        val major = Path()
        val middle = Path()
        val minor = Path()
        val fine = Stroke(1.dp.toPx())
        val bold = Stroke(1.55.dp.toPx())
        val markCount = divisions * needle.last
        for (i in -6..markCount + 6) {
            val radians = angle(i.toFloat(), markCount)
            val vector = Offset(sin(radians), -cos(radians))
            val stop = i in 0..markCount && i % divisions == 0
            val midpoint = i % (divisions / 2) == 0
            val tick = when {
                stop -> major
                midpoint -> middle
                else -> minor
            }
            val start = pivot + vector * 724.dp.toPx()
            val end = pivot + vector * (if (stop) 701.dp else if (midpoint) 710.dp else 717.dp).toPx()
            tick.moveTo(start.x, start.y)
            tick.lineTo(end.x, end.y)
        }
        val steel = Brush.verticalGradient(
            0f to lerp(colors.surfaceContainerHigh, colors.primary, .065f),
            .16f to colors.surfaceContainer,
            1f to colors.background,
            startY = 20.dp.toPx(), endY = 119.dp.toPx()
        )
        val top = Offset(pivot.x, 20.dp.toPx())
        val tip = Path().apply {
            moveTo(pivot.x - 4.dp.toPx(), 9.dp.toPx())
            lineTo(pivot.x + 4.dp.toPx(), 9.dp.toPx())
            lineTo(pivot.x, 14.dp.toPx())
            close()
        }
        val spread = if (focused) 36.dp.toPx() else 29.dp.toPx()
        val reflection = Brush.radialGradient(
            listOf(colors.primary.copy(if (focused) .29f else .13f), colors.primary.copy(0f)),
            center = Offset(pivot.x, 26.dp.toPx()), radius = spread
        )
        val rim = lerp(colors.outline, colors.surfaceContainerHigh, .72f)
        val light = lerp(colors.onSurface, colors.onSurfaceVariant, .28f)
        val hairline = Stroke(.8.dp.toPx())
        onDrawBehind {
            clipRect {
                scale(scaleX = horizontal, scaleY = 1f, pivot = Offset.Zero) {
                    drawCircle(steel, radius, pivot)
                    drawCircle(rim, radius, pivot, style = hairline)
                    drawPath(minor, colors.outline.copy(.60f), style = fine)
                    drawPath(middle, colors.outline, style = fine)
                    drawPath(major, light, style = bold)
                    val theta = angle(needle.position, needle.last) * if (rtl) -1f else 1f
                    rotate(theta * 180f / Math.PI.toFloat(), pivot) {
                        drawCircle(reflection, spread, Offset(pivot.x, 26.dp.toPx()))
                        drawPath(tip, colors.primary)
                        drawLine(colors.primary, top, Offset(pivot.x, 54.dp.toPx()),
                            strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
            }
        }
    }
}
