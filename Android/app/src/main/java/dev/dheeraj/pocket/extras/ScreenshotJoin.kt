package dev.dheeraj.pocket.extras

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Size
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class JoinedSource(val photo: PhotoSource, val small: Bitmap, val strip: Strip)
internal class JoinedProject(val images: List<JoinedSource>, val initial: StitchPlan)

internal object ScreenshotJoin {
    private fun rowSignature(bitmap: Bitmap): Strip {
        val height = bitmap.height
        val width = bitmap.width
        val line = IntArray(width)
        val row = IntArray(height * Strip.COLUMNS)
        for (i in 0 until height) {
            bitmap.getPixels(line, 0, width, 0, i, width, 1)
            for (j in 0 until Strip.COLUMNS) {
                val x = (width * (.037f + (j + .5f) / Strip.COLUMNS * .926f)).toInt().coerceIn(0, width - 1)
                val pixel = line[x]
                row[i * Strip.COLUMNS + j] = ((pixel shr 16 and 255) * 3 + (pixel shr 8 and 255) * 5 +
                    (pixel and 255) * 2) / 10
            }
        }
        return Strip(height, row)
    }

    fun open(sources: List<PhotoSource>, check: () -> Unit): JoinedProject {
        if (sources.isEmpty() || sources.size > 20) throw ToolException("Choose up to 20 screenshots.")
        val width = min(2048, sources.minOf { it.dimensions.width })
        if (width < 32) throw ToolException("Choose pictures at least 32 pixels wide.")
        val pictures = sources.map { photo ->
            check()
            val size = photo.dimensions
            val h = size.height.toLong() * width / size.width
            if (h !in 20..48_000) throw ToolException("This image is too tall or narrow to join.")
            val upright = PhotoEngine.decode(photo.file, 8_500_000) { Size(width, h.toInt()) }
            try {
                val scale = minOf(1f, 480f / upright.width, 880f / upright.height)
                val sample = Bitmap.createScaledBitmap(upright, max(1, (upright.width * scale).roundToInt()),
                    max(1, (upright.height * scale).roundToInt()), true)
                val strip = if (upright.width == width && upright.height == h.toInt() && h <= 5000)
                    rowSignature(upright) else Strip(1, IntArray(Strip.COLUMNS))
                JoinedSource(photo, sample, strip)
            } finally {
                if (upright.width > 480 || upright.height > 880) upright.recycle()
            }
        }
        return order(pictures, width, check)
    }

    fun order(images: List<JoinedSource>, width: Int, check: () -> Unit): JoinedProject {
        val heights = images.map { it.photo.dimensions.let { size -> (size.height.toLong() * width / size.width).toInt() } }
        val seams = ArrayList<Seam>()
        images.zipWithNext { a,b ->
            check()
            val auto = ScreenshotMatch.between(a.strip, b.strip, check)
            val occupied = seams.lastOrNull()?.start ?: 0
            seams += if (occupied + auto.end + 12 >= a.strip.height) Seam() else auto
        }
        return JoinedProject(images, StitchPlan(width, heights, seams))
    }

    /** Each input is decoded once at the resolution needed for the final common width. */
    fun save(images: List<JoinedSource>, plan: StitchPlan, target: File, check: () -> Unit): OutputFile {
        val pixels = (Runtime.getRuntime().maxMemory() / 13).coerceIn(4_000_000L, 17_000_000L)
        val size = plan.output(pixels)
        val result = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(result)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            var y = 0
            var sourceY = 0
            images.forEachIndexed { i, photo ->
                check()
                val h = plan.heights[i]
                val cut = plan.cuts[i]
                val next = ((sourceY + cut.height).toDouble() * size.height / plan.height).roundToInt()
                if (next <= y) throw ToolException("The result would drop a very short strip. Reduce the number of images.")
                val upright = PhotoEngine.decode(photo.photo.file, pixels.coerceAtMost(9_000_000)) {
                    Size(size.width, max(1, (h.toDouble() * size.width / plan.width).roundToInt()))
                }
                try {
                    val a = (cut.top.toDouble() / h * upright.height).roundToInt().coerceIn(0, upright.height - 1)
                    val b = (cut.bottom.toDouble() / h * upright.height).roundToInt().coerceIn(a + 1, upright.height)
                    canvas.drawBitmap(upright, Rect(0, a, upright.width, b), Rect(0, y, size.width, next), paint)
                } finally { upright.recycle() }
                y = next
                sourceY += cut.height
            }
            check()
            return ScreenshotCopies.png(result, target)
        } finally { result.recycle() }
    }
}
