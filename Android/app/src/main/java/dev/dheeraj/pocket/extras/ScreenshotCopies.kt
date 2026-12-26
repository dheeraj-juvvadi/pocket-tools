package dev.dheeraj.pocket.extras

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.io.IOException

internal object ScreenshotCopies {
    /** Only rendered pixels reach the new encoder. No source chunks, OCR, layers, or filenames travel with them. */
    fun redact(source: File, covers: List<Cover>, target: File, check: () -> Unit): OutputFile {
        require(covers.isNotEmpty())
        val upright = PhotoEngine.preview(source, 12_288) ?: throw ToolException("Couldn’t read this image.")
        val w = upright.width
        val h = upright.height
        val copy = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            check()
            val canvas = Canvas(copy)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(upright, 0f, 0f, null)
            upright.recycle()
            val fill = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }
            for (cover in covers) {
                val bounds = cover.bounds.pixels(w, h)
                fill.color = if (cover.white) Color.WHITE else Color.BLACK
                canvas.drawRect(Rect(bounds[0], bounds[1], bounds[2], bounds[3]), fill)
            }
            check()
            return png(copy, target)
        } finally {
            if (!upright.isRecycled) upright.recycle()
            copy.recycle()
        }
    }

    fun png(copy: Bitmap, file: File): OutputFile {
        file.outputStream().buffered().use {
            if (!copy.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Image encoding failed")
        }
        return OutputFile(file, file.name, "image/png", copy.width.toString() + " × " + copy.height)
    }
}
