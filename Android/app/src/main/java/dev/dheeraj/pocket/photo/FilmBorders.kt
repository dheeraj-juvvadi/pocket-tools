package dev.dheeraj.pocket.photo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.min
import kotlin.math.roundToInt

/** Draw directly on the edited copy. No second full-resolution raster and no change in output size. */
internal fun filmEdges(bitmap: Bitmap, grade: Grade) {
    if (grade.amount == 0 || grade.border == FilmBorder.Off || grade.look.film == null) return
    val c = Canvas(bitmap)
    val w = bitmap.width.toFloat()
    val h = bitmap.height.toFloat()
    val s = min(w, h)
    if (s < 16f) return
    val opacity = (grade.amount * 2.55f).roundToInt()
    val stock = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (grade.border == FilmBorder.Paper) Color.rgb(252, 249, 239) else Color.rgb(22, 20, 18)
        alpha = opacity
    }
    val perforation = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(239, 231, 210)
        alpha = opacity
    }
    val paper = grade.border == FilmBorder.Paper
    val roll = grade.border == FilmBorder.Strip
    val across = w >= h
    val thin = s * .025f
    val fat = s * .082f
    val left = when {
        paper -> s * .041f
        roll && across -> thin
        else -> fat
    }
    val right = if (grade.border == FilmBorder.Gate) thin else left
    val top = when {
        paper -> left
        roll && !across -> thin
        else -> fat
    }
    val bottom = if (paper) left * 2.25f else top
    val radius = if (paper) .001f * s else if (roll) .01f * s else .035f * s
    val mask = Path().apply {
        fillType = Path.FillType.EVEN_ODD
        addRect(0f, 0f, w, h, Path.Direction.CW)
        addRoundRect(RectF(left, top, w - right, h - bottom), radius, radius, Path.Direction.CW)
    }
    c.drawPath(mask, stock)
    if (roll) {
        val length = if (across) w else h
        val count = (length / (s * .13f)).roundToInt().coerceIn(5, 180)
        val gap = length / count
        for (i in 0 until count) {
            val y = gap * (i + .5f)
            for (j in 0..1) {
                val x = if (j == 0) fat * .48f else s - fat * .48f
                val a = if (across) y else x
                val b = if (across) x else y
                val dw = if (across) gap * .215f else fat * .218f
                val dh = if (across) fat * .218f else gap * .215f
                c.drawRoundRect(a - dw, b - dh, a + dw, b + dh, .007f * s, .007f * s, perforation)
            }
        }
    }
    if (grade.border == FilmBorder.Gate) {
        c.drawRoundRect(.014f * s, h * .45f, .065f * s, h * .55f, s * .011f, s * .011f, perforation)
    }
}
