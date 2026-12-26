package dev.dheeraj.pocket.scan

import java.io.Serializable
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

internal const val MAX_SCAN_PAGES = 100

/** Fraction of the visible, upright image. The origin is its top-left corner. */
internal data class Corner(val x: Float, val y: Float) : Serializable {
    fun clockwise() = Corner(1f - y, x)
    fun bounded() = Corner(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))

    /** Undo display rotation and EXIF, including mirrored orientations, before sampling the file. */
    fun toSource(turns: Int, orientation: Int): Corner {
        var p = this
        repeat((4 - turns % 4) % 4) { p = p.clockwise() }
        val (u, v) = p
        return when (orientation) {
            2 -> Corner(1f - u, v)
            3 -> Corner(1f - u, 1f - v)
            4 -> Corner(u, 1f - v)
            5 -> Corner(v, u)
            6 -> Corner(v, 1f - u)
            7 -> Corner(1f - v, 1f - u)
            8 -> Corner(1f - v, u)
            else -> p
        }
    }
}

internal data class Crop(val points: List<Corner>) : Serializable {
    companion object {
        val Full = Crop(listOf(Corner(0f, 0f), Corner(1f, 0f), Corner(1f, 1f), Corner(0f, 1f)))
    }

    fun isValid(): Boolean {
        if (points.size != 4 || points.any { it.x !in 0f..1f || it.y !in 0f..1f }) return false
        // A positive cross product at each corner keeps the quad convex and prevents fold-overs.
        for (index in points.indices) {
            val a = points[index]
            val b = points[(index + 1) % 4]
            val c = points[(index + 2) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            if (dx * dx + dy * dy < .0016f || dx * (c.y - b.y) - dy * (c.x - b.x) < .005f) return false
        }
        return true
    }

    fun move(index: Int, corner: Corner): Crop {
        val next = Crop(points.toMutableList().apply { set(index, corner.bounded()) })
        return if (next.isValid()) next else this
    }

    fun clockwise(): Crop = Crop(List(4) { points[(it + 3) % 4].clockwise() })
}

internal enum class Finish(val title: String) { Original("Original"), Paper("Clean"), Grey("Grey"), Ink("Ink") }

internal data class ScanPage(
    val source: String,
    val orientation: Int,
    val key: String = UUID.randomUUID().toString(),
    val turns: Int = 0,
    val crop: Crop = Crop.Full,
    val finish: Finish = Finish.Original
) : Serializable {
    fun rotate() = copy(turns = (turns + 1) % 4, crop = crop.clockwise())

    fun projection(width: Int, height: Int, maxEdge: Int): Projection {
        require(width > 0 && height > 0 && maxEdge > 0 && crop.isValid())
        val src = FloatArray(8)
        crop.points.forEachIndexed { i, point ->
            val p = point.toSource(turns, orientation)
            src[i * 2] = p.x * width
            src[i * 2 + 1] = p.y * height
        }
        fun edge(a: Int, b: Int) = hypot(src[a] - src[b], src[a + 1] - src[b + 1])
        val w = max(edge(0, 2), edge(4, 6))
        val h = max(edge(0, 6), edge(2, 4))
        val scale = (maxEdge / max(w, h)).coerceAtMost(1f)
        return Projection(src, (w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
    }
}

internal class Projection(val source: FloatArray, val width: Int, val height: Int)

internal data class ScanBook(val pages: List<ScanPage> = emptyList(), val selected: Int = 0) : Serializable {
    init {
        require(pages.size <= MAX_SCAN_PAGES)
        require(if (pages.isEmpty()) selected == 0 else selected in pages.indices)
    }

    val current: ScanPage? get() = pages.getOrNull(selected)
    val remaining: Int get() = MAX_SCAN_PAGES - pages.size

    fun append(items: List<ScanPage>): ScanBook {
        if (items.isEmpty() || remaining == 0) return this
        return ScanBook(pages + items.take(remaining), pages.size)
    }

    fun update(page: ScanPage) = copy(pages = pages.map { if (it.key == page.key) page else it })

    fun move(from: Int, to: Int): ScanBook {
        if (from !in pages.indices || to !in pages.indices || from == to) return this
        return ScanBook(pages.toMutableList().apply { add(to, removeAt(from)) }, to)
    }

    fun removeCurrent(): ScanBook {
        if (current == null) return this
        val result = pages.toMutableList().apply { removeAt(selected) }
        return ScanBook(result, minOf(selected, result.lastIndex).coerceAtLeast(0))
    }

    fun duplicateCurrent(): ScanBook {
        val source = current ?: return this
        if (remaining == 0) return this
        val duplicate = source.copy(key = UUID.randomUUID().toString())
        return ScanBook(pages.toMutableList().apply { add(selected + 1, duplicate) }, selected + 1)
    }
}
