package dev.dheeraj.pocket.extras

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class InkPoint(val x: Float, val y: Float) {
    init { require(x.isFinite() && y.isFinite()) }
    fun mid(other: InkPoint) = InkPoint((x + other.x) / 2, (y + other.y) / 2)
}

internal enum class InkColour(val label: String, val rgb: Int) {
    Blue("Blue", 0x164AA8), Black("Black", 0x14161A), Red("Red", 0xAD282D)
}

/** A stroke is smoothed once, in pad coordinates. PDF and on-screen strokes share these points. */
internal data class Handwriting(val strokes: List<List<InkPoint>>, val aspect: Float) {
    init {
        require(aspect.isFinite() && aspect > 0f && strokes.isNotEmpty())
        require(strokes.all { stroke -> stroke.size >= 2 && stroke.all { it.x in 0f..1f && it.y in 0f..1f } })
    }

    companion object {
        fun normalize(lines: List<List<InkPoint>>): Handwriting? {
            val all = lines.flatten()
            if (all.size < 2) return null
            val l = all.minOf { it.x }
            val r = all.maxOf { it.x }
            val t = all.minOf { it.y }
            val b = all.maxOf { it.y }
            if (r - l < 6f && b - t < 6f) return null
            val span = max(r - l, b - t)
            val pad = .035f * span
            val width = (r - l) + pad * 2
            val height = (b - t) + pad * 2
            fun relative(p: InkPoint) = InkPoint(((p.x - l + pad) / width).coerceIn(0f, 1f),
                ((p.y - t + pad) / height).coerceIn(0f, 1f))
            val traces = lines.filter { it.isNotEmpty() }.map { line ->
                val path = ArrayList<InkPoint>()
                path += relative(line.first())
                for (index in 1 until line.lastIndex) {
                    val a = line[index - 1].mid(line[index])
                    val b0 = line[index]
                    val c = line[index].mid(line[index + 1])
                    path += relative(a)
                    path += relative(a.mid(b0).mid(b0.mid(c)))
                }
                path += relative(line.last())
                path
            }
            return Handwriting(traces, width / height)
        }
    }
}

internal data class InkMark(
    val pen: Handwriting,
    val box: Region,
    val colour: InkColour,
    val stroke: Float = .0125f
) {
    init { require(stroke in .001f..0.1f && box.width > 0 && box.height > 0) }

    fun scale(pageAspect: Float, fraction: Float): InkMark {
        val w = min(fraction.coerceIn(.06f, .96f), .96f * pen.aspect / pageAspect)
        return copy(box = Region.centered(box.midX, box.midY, w, w * pageAspect / pen.aspect))
    }
}

/** Crop boxes can have a non-zero origin. PDF coordinates start at the lower left before page rotation. */
internal class PageSpace(val x0: Double, val y0: Double, val w: Double, val h: Double, val rotation: Int) {
    init { require(w > 0 && h > 0 && rotation in setOf(0,90,180,270)) }
    fun xy(x: Double, y: Double): Pair<Double, Double> = when (rotation) {
        90 -> (x0 + w * y) to (y0 + h * x)
        180 -> (x0 + w * (1.0 - x)) to (y0 + h * y)
        270 -> (x0 + w * (1.0 - y)) to (y0 + h * (1.0 - x))
        else -> (x0 + w * x) to (y0 + h * (1.0 - y))
    }

    private fun value(v: Double): String = String.format(Locale.ROOT, "%.4f", v)

    fun commands(mark: InkMark): ByteArray = buildString {
        val rgb = mark.colour.rgb
        append("q\n1 J 1 j\n")
        for (offset in listOf(16,8,0)) append(value((rgb shr offset and 255) / 255.0)).append(' ')
        append("RG\n")
        val width = (if (rotation % 180 == 0) w else h) * mark.box.width
        append(value(width * mark.stroke)).append(" w\n")
        for (segment in mark.pen.strokes) {
            for ((i,p) in segment.withIndex()) {
                val (u,v) = xy(mark.box.l + p.x.toDouble() * mark.box.width, mark.box.t + p.y.toDouble() * mark.box.height)
                append(value(u)).append(' ').append(value(v)).append(if (i == 0) " m\n" else " l\n")
            }
            append("S\n")
        }
        append("Q\n")
    }.toByteArray(Charsets.US_ASCII)

    companion object {
        fun of(source: PdfFile, page: PdfPage): PageSpace {
            fun bounds(key: String): List<Double>? {
                val a = (source.resolve(page.dict[key]) as? PdfArray)?.items ?: return null
                if (a.size != 4) return null
                val v = a.map {
                    val value = (source.resolve(it) as? PdfNumber)?.double ?: return null
                    if (value !in -10_000_000.0..10_000_000.0) return null
                    value
                }
                return listOf(min(v[0],v[2]),min(v[1],v[3]),max(v[0],v[2]),max(v[1],v[3]))
            }
            val media = bounds("MediaBox") ?: throw ToolException("This page is missing its print size.")
            val crop = bounds("CropBox") ?: media
            val l = max(media[0],crop[0])
            val b = max(media[1],crop[1])
            val w = min(media[2],crop[2]) - l
            val h = min(media[3],crop[3]) - b
            if (w <= 0 || h <= 0) throw ToolException("This page has an invalid crop.")
            val turn = (source.resolve(page.dict["Rotate"]) as? PdfNumber)?.int?.mod(360) ?: 0
            if (turn % 90 != 0) throw ToolException("This page uses an unsupported rotation.")
            return PageSpace(l, b, w, h, turn)
        }
    }
}
