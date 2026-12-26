package dev.dheeraj.pocket.extras

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.floor
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.QuickOut

internal enum class Subject(val miniature: String) {
    Pages("pdf"), Photos("photo"), Code("qr"), Covers("cover"), Join("stitch"), Pen("sign")
}

@Composable
internal fun SubjectArt(subject: Subject, modifier: Modifier = Modifier) {
    val open = remember(subject) { Animatable(0f) }
    LaunchedEffect(open) { open.animateTo(1f, tween(285, easing = QuickOut)) }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth * .58f, maxHeight * .75f, 232.dp)
        val stack = subject == Subject.Pages || subject == Subject.Photos || subject == Subject.Join
        if (stack) {
            PocketArt(if (subject == Subject.Pages) "text" else "resize",
                Modifier.size(side * .79f).graphicsLayer {
                    translationX = -side.toPx() * .23f * open.value
                    translationY = -side.toPx() * .085f * open.value
                    rotationZ = -16f * open.value
                })
        }
        PocketArt(subject.miniature, Modifier.size(side).graphicsLayer {
            val t = open.value
            translationY = (1f - t) * 12.dp.toPx()
            translationX = if (stack) side.toPx() * .12f * t else 0f
            rotationZ = (if (stack) 6f else 0f) * t - 8f * (1f - t)
            scaleX = .92f + .08f * t
            scaleY = scaleX
        })
    }
}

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
