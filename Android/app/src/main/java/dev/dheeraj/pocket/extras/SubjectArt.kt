package dev.dheeraj.pocket.extras

import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.hypot

internal enum class Subject { Pages, Photos, Code }

/** Sheets of one size standing behind each other. Width and height are relative to the space available. */
private class Stack(val width: Float, val height: Float, val sheets: Int)

/**
 * What the tool works on, as thin planes in the dark. Light catches the near edges only, and one line of the accent
 * marks where the work happens.
 */
@Composable
internal fun SubjectArt(subject: Subject, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val code = if (subject == Subject.Code) CodeSample else null
    Spacer(
        modifier.drawWithCache {
            onDrawBehind {
                val ground = scheme.background
                val light = scheme.onBackground
                when (subject) {
                    Subject.Pages -> {
                        val stack = Stack(1f, 1.38f, 5)
                        for (depth in 4 downTo 0) plane(depth, stack, ground, light)
                        text(stack, light)
                        beam(stack, 0.62f, scheme.primary)
                    }
                    Subject.Photos -> {
                        val stack = Stack(1.32f, 1f, 4)
                        for (depth in 3 downTo 0) plane(depth, stack, ground, light)
                        ridge(stack, light)
                        beam(stack, 0.5f, scheme.primary)
                    }
                    Subject.Code -> {
                        val stack = Stack(1.16f, 1.16f, 1)
                        plane(0, stack, ground, light)
                        if (code != null) modules(stack, code, light)
                        beam(stack, 0.5f, scheme.primary)
                    }
                }
            }
        },
    )
}

/**
 * Maps a point on a sheet to the canvas. Sheets lean back to the right and stand behind one another. [u] and [v] run
 * from 0 to 1 across the sheet.
 */
private fun DrawScope.at(stack: Stack, u: Float, v: Float, depth: Int = 0): Offset {
    val unit = minOf(size.width * 0.5f, size.height * 0.6f)
    val behind = (stack.sheets - 1) / 2f
    val x = (u - 0.5f) * stack.width * unit
    val y = (v - 0.5f) * stack.height * unit
    // A shear with a little foreshortening reads as a plane turned away, without needing real perspective.
    return Offset(
        size.width * 0.5f + x * 0.86f + (depth - behind) * unit * 0.17f,
        size.height * 0.5f + y - x * 0.2f - (depth - behind) * unit * 0.085f,
    )
}

private fun DrawScope.quad(stack: Stack, depth: Int, u0: Float = 0f, v0: Float = 0f, u1: Float = 1f, v1: Float = 1f) = Path().apply {
    val corners = listOf(at(stack, u0, v0, depth), at(stack, u1, v0, depth), at(stack, u1, v1, depth), at(stack, u0, v1, depth))
    moveTo(corners[0].x, corners[0].y)
    corners.drop(1).forEach { lineTo(it.x, it.y) }
    close()
}

private fun DrawScope.plane(depth: Int, stack: Stack, ground: Color, light: Color) {
    val near = 1f - depth / stack.sheets.toFloat()
    val outline = quad(stack, depth)
    val from = at(stack, 0f, 0f, depth)
    val to = at(stack, 1f, 1f, depth)
    drawPath(outline, Brush.linearGradient(listOf(lerp(ground, light, 0.03f + 0.07f * near), lerp(ground, light, 0.015f)), from, to))
    drawPath(
        outline,
        Brush.linearGradient(listOf(light.copy(alpha = 0.18f + 0.62f * near), light.copy(alpha = 0.05f)), from, at(stack, 0.9f, 0.8f, depth)),
        style = Stroke(1.dp.toPx()),
    )
}

private fun DrawScope.text(stack: Stack, light: Color) {
    listOf(0.44f, 0f, 0.74f, 0.7f, 0.74f, 0.52f, 0f, 0.74f, 0.66f, 0.74f, 0.3f).forEachIndexed { index, length ->
        if (length == 0f) return@forEachIndexed
        val v = 0.14f + index * 0.068f
        drawLine(
            light.copy(alpha = (0.5f - index * 0.035f) * if (index == 0) 1.5f else 0.8f),
            at(stack, 0.13f, v), at(stack, 0.13f + length, v), (if (index == 0) 2.5f else 1.5f).dp.toPx(),
        )
    }
}

private fun DrawScope.ridge(stack: Stack, light: Color) {
    val heights = floatArrayOf(0.74f, 0.7f, 0.5f, 0.24f, 0.42f, 0.66f, 0.56f, 0.44f, 0.6f, 0.72f, 0.76f)
    for (layer in 0..5) {
        val points = heights.mapIndexed { index, height ->
            at(stack, 0.06f + 0.88f * index / heights.lastIndex, height + (0.9f - height) * layer / 6f)
        }
        val path = Path().apply { moveTo(points[0].x, points[0].y) }
        // Curving between midpoints makes hills, where straight segments would read as a chart.
        for (index in 1 until points.lastIndex) {
            val next = (points[index] + points[index + 1]) / 2f
            path.quadraticTo(points[index].x, points[index].y, next.x, next.y)
        }
        path.lineTo(points.last().x, points.last().y)
        drawPath(path, light.copy(alpha = 0.62f - layer * 0.1f), style = Stroke(1.dp.toPx()))
    }
}

private val CodeSample by lazy { QrMatrix.of("Pocket") }

private fun DrawScope.modules(stack: Stack, code: QrMatrix, light: Color) {
    val cell = 0.8f / code.size
    for (y in 0 until code.size) for (x in 0 until code.size) {
        if (!code[x, y]) continue
        val u = 0.1f + x * cell
        val v = 0.1f + y * cell
        val glow = (0.85f - 0.62f * hypot(u, v)).coerceAtLeast(0.08f)
        drawPath(quad(stack, 0, u, v, u + cell * 0.86f, v + cell * 0.86f), light.copy(alpha = glow))
    }
}

/** The accent line across the front sheet, fading out past its far edge. */
private fun DrawScope.beam(stack: Stack, v: Float, accent: Color) {
    val from = at(stack, -0.16f, v)
    val to = at(stack, 1.75f, v)
    val fade = Brush.horizontalGradient(
        0f to accent.copy(alpha = 0f), 0.1f to accent, 0.5f to accent, 1f to accent.copy(alpha = 0f), startX = from.x, endX = to.x,
    )
    val glow = Brush.horizontalGradient(
        0f to accent.copy(alpha = 0f), 0.1f to accent.copy(alpha = 0.14f), 0.5f to accent.copy(alpha = 0.14f), 1f to accent.copy(alpha = 0f),
        startX = from.x, endX = to.x,
    )
    drawLine(glow, from, to, 9.dp.toPx())
    drawLine(fade, from, to, 1.5.dp.toPx())
}

/**
 * Fine marks across the width, lit from the left up to [fraction]. With [units] that fit, each mark is one of them,
 * such as a page.
 */
internal fun DrawScope.marks(units: Int?, fraction: Float?, lit: Color, idle: Color) {
    val width = 2.dp.toPx()
    val count = units?.takeIf { it > 1 && size.width / it >= width * 2.5f } ?: maxOf(2, floor(size.width / 7.dp.toPx()).toInt())
    // Few units become wide segments, so eight pages still read as a bar rather than eight stray lines.
    val gap = minOf(5.dp.toPx(), size.width / count * 0.5f)
    val step = (size.width + gap) / count
    val mark = if (units == count) step - gap else width
    for (i in 0 until count) {
        val on = fraction != null && (i + 0.5f) / count <= fraction
        val x = if (units == count) i * step + mark / 2 else width / 2 + i * (size.width - width) / (count - 1)
        val inset = if (on) 0f else size.height * 0.25f
        drawLine(if (on) lit else idle, Offset(x, inset), Offset(x, size.height - inset), mark, StrokeCap.Butt)
    }
}
