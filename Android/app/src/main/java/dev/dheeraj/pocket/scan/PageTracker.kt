package dev.dheeraj.pocket.scan

import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class PageHint(val label: String) {
    Frame("Fit all four corners in view"),
    Closer("Move closer to the page"),
    Back("Move back a little"),
    Light("Try a brighter spot"),
    Hold("Hold still to scan"),
    Manual("Tap the shutter to scan")
}

internal data class PageGuide(
    val hint: PageHint = PageHint.Frame,
    val outline: Crop? = null,
    val capture: Boolean = false
)

/** Each camera session owns one tracker. Only one frame is analysed at a time. */
internal class PageTracker(private val rotation: Int, private val front: Boolean) {
    private var light = IntArray(0)
    private var anchor: Crop? = null
    private var since = 0L
    private var last = 0L
    private var count = 0
    private var captured = false

    fun read(bytes: ByteArray, width: Int, height: Int, stride: Int, now: Long): PageGuide {
        if (captured) return PageGuide()
        if (width < 48 || height < 48 || stride < width ||
            (height - 1L) * stride + width > bytes.size) return lost()

        val scale = minOf(1f, 320f / maxOf(width, height))
        val w = (width * scale).roundToInt()
        val h = (height * scale).roundToInt()
        if (w < 48 || h < 48) return lost()
        if (light.size != w * h) light = IntArray(w * h)
        var bright = 0
        for (y in 0 until h) {
            val offset = (y * height / h) * stride
            for (x in 0 until w) {
                val value = bytes[offset + x * width / w].toInt() and 255
                light[y * w + x] = value
                if (value >= 60) bright++
            }
        }
        if (bright < light.size / 6) return lost(PageHint.Light)

        val crop = DocumentEdges.findLuma(w, h, light) ?: return lost()
        val points = crop.points
        if (points.any { it.x !in 0.025f..0.975f || it.y !in 0.025f..0.975f }) {
            return lost(PageHint.Back, crop)
        }
        var area = 0f
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % 4]
            area += a.x * b.y - b.x * a.y
        }
        if (area / 2f < .36f) return lost(PageHint.Closer, crop)
        if (!looksLikePaper(points, w, h)) return lost()

        // Compare with the first sample, so a steady pan cannot accumulate as a stable page.
        val first = anchor
        if (first == null || now - last !in 1L..450L || points.indices.any { index ->
            val a = first.points[index]
            val b = points[index]
            abs(a.x - b.x) > .025f || abs(a.y - b.y) > .025f
        }) {
            anchor = crop
            since = now
            count = 0
        }
        last = now
        count++
        captured = count >= 5 && now - since >= 850L
        return PageGuide(PageHint.Hold, upright(crop), captured)
    }

    private fun lost(hint: PageHint = PageHint.Frame, crop: Crop? = null): PageGuide {
        anchor = null
        return PageGuide(hint, crop?.let(::upright))
    }

    private fun upright(raw: Crop): Crop {
        var crop = raw
        repeat(rotation / 90) { crop = crop.clockwise() }
        if (!front) return crop
        return Crop(listOf(1, 0, 3, 2).map {
            val p = crop.points[it]
            Corner(1f - p.x, p.y)
        })
    }

    /** Look for a dominant light paper tone inside the quad, allowing shadows and text.
     * Repeated dark/light tiles and hollow rectangular frames should never arm capture. */
    private fun looksLikePaper(points: List<Corner>, w: Int, h: Int): Boolean {
        val (tl, tr, br, bl) = points
        val samples = IntArray(17 * 17)
        var n = 0
        for (row in 1..17) {
            val v = row / 18f
            val x0 = tl.x + v * (bl.x - tl.x)
            val y0 = tl.y + v * (bl.y - tl.y)
            val x1 = tr.x + v * (br.x - tr.x)
            val y1 = tr.y + v * (br.y - tr.y)
            for (col in 1..17) {
                val u = col / 18f
                val x = ((x0 + u * (x1 - x0)) * (w - 1)).roundToInt()
                val y = ((y0 + u * (y1 - y0)) * (h - 1)).roundToInt()
                samples[n++] = light[y * w + x]
            }
        }
        samples.sort()
        val paper = samples[n * 3 / 4]
        return paper >= 105 && samples[n / 3] >= paper - 54
    }
}
