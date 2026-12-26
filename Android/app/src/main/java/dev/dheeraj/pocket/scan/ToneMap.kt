package dev.dheeraj.pocket.scan

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Estimate the paper colour in small overlapping parts of a preview. Interpolating local
 * white points removes broad shadows while retaining thin ink strokes and coloured stamps.
 * Full resolution processing needs only a single scanline besides the output bitmap.
 */
internal class ToneMap(sample: IntArray, width: Int, height: Int) {
    private val columns = (width / 14).coerceIn(1, 20)
    private val rows = (height / 14).coerceIn(1, 20)
    private val gains = IntArray((columns + 1) * (rows + 1))

    init {
        require(width > 0 && height > 0 && sample.size == width * height)
        val hist = IntArray(256)
        val radiusX = max(1, width / columns)
        val radiusY = max(1, height / rows)
        for (gy in 0..rows) {
            val y = gy * height / rows
            for (gx in 0..columns) {
                val x = gx * width / columns
                hist.fill(0)
                var n = 0
                for (r in (y - radiusY).coerceAtLeast(0) until minOf(height, y + radiusY)) {
                    for (c in (x - radiusX).coerceAtLeast(0) until minOf(width, x + radiusX)) {
                        // Saturated stamps are dark in luma but their strongest channel can
                        // be as bright as paper. Preserve that channel when estimating gain.
                        val pixel = sample[r * width + c]
                        val brightest = maxOf(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255)
                        hist[brightest]++
                        n++
                    }
                }
                // A bright percentile ignores dark text and rejects a few specular highlights.
                var count = 0
                var white = 255
                while (white > 92) {
                    count += hist[white]
                    if (count * 10 >= n) break
                    white--
                }
                gains[gy * (columns + 1) + gx] = (262f * 256f / white).roundToInt()
            }
        }
    }

    fun apply(line: IntArray, y: Int, height: Int, finish: Finish) {
        if (finish == Finish.Original) return
        val fy = y * rows * 256 / height
        val base = (fy shr 8) * (columns + 1)
        val v = fy and 255
        fun gainAt(column: Int): Int {
            val p = base + column
            return (gains[p] * (256 - v) + gains[p + columns + 1] * v) shr 8
        }
        var previous = -1
        var left = 0
        var right = 0
        for (x in line.indices) {
            val fx = x * columns * 256 / line.size
            val gx = fx shr 8
            if (gx != previous) {
                previous = gx
                left = gainAt(gx)
                right = gainAt(gx + 1)
            }
            val gain = left + (((right - left) * (fx and 255)) shr 8)
            val pixel = line[x]
            if (finish == Finish.Paper) {
                val r = channel(pixel shr 16 and 255, gain)
                val g = channel(pixel shr 8 and 255, gain)
                val b = channel(pixel and 255, gain)
                line[x] = -0x1000000 or (r shl 16) or (g shl 8) or b
            } else {
                val light = channel(luma(pixel), gain)
                val mono = if (finish == Finish.Ink) ((light - 176) * 11).coerceIn(0, 255) else light
                line[x] = -0x1000000 or (mono * 0x10101)
            }
        }
    }

    private fun channel(value: Int, gain: Int): Int =
        ((((value * gain) shr 8) * 9 - 180) shr 3).coerceIn(0, 255)
}
