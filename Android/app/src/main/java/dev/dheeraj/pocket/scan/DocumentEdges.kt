package dev.dheeraj.pocket.scan

import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared by the viewfinder and editor. The input is a thumbnail. */
internal object DocumentEdges {
    private data class Hit(val along: Int, val across: Float)
    private data class Line(val slope: Float, val intercept: Float)

    fun find(width: Int, height: Int, colors: IntArray, strict: Boolean = false): Crop? {
        if (width < 48 || height < 48 || colors.size.toLong() != width.toLong() * height) return null
        return findLuma(width, height, IntArray(colors.size) { luma(colors[it]) }, strict)
    }

    fun findLuma(width: Int, height: Int, lum: IntArray, strict: Boolean = true): Crop? {
        if (width < 48 || height < 48 || lum.size.toLong() != width.toLong() * height) return null

        // Search perpendicular to each edge. A candidate must be supported by a contiguous
        // run of scan lines. This avoids snapping a corner to a lone shadow or text fragment.
        fun side(vertical: Boolean, reverse: Boolean): Line? {
            val span = if (vertical) height else width
            val depth = if (vertical) width else height
            val step = if (vertical) 1 else width
            val hits = ArrayList<Hit>()
            for (row in 1 until span - 1) {
                val start = if (vertical) row * width else row
                var strongest = 0
                var edge = 0
                for (i in 2 until depth / 2) {
                    val column = if (reverse) depth - i else i
                    val at = start + column * step
                    val delta = lum[at] + lum[at + step] - lum[at - step] - lum[at - 2 * step]
                    val strength = if (reverse) -delta else delta
                    if (strength > strongest) {
                        strongest = strength
                        edge = column
                    }
                    if (strongest >= 55 && strength < strongest / 2) break
                }
                if (strongest >= 55) hits.add(Hit(row, edge.toFloat()))
            }
            if (hits.size < span / 4) return null

            // Search a small slope range and vote for the most consistent intercept.
            val votes = IntArray(depth + 2 * span + 8)
            var best = 0
            var winner = Line(0f, 0f)
            for (s in -66..66) {
                votes.fill(0)
                val slope = s / 100f
                for ((row, column) in hits) {
                    val k = (column - row * slope).roundToInt() + span + 3
                    for (v in (k - 1)..(k + 1)) {
                        if (++votes[v] > best) {
                            best = votes[v]
                            winner = Line(slope, (v - span - 3).toFloat())
                        }
                    }
                }
            }
            if (best < span * .23f) return null
            val match = hits.filter { abs(it.across - winner.intercept - it.along * winner.slope) <= 2.5f }
            val run = match.last().along - match.first().along
            if (run < span * .3f || match.size < run * .46f) return null
            val meanX = match.sumOf { it.along } / match.size.toFloat()
            val meanY = match.sumOf { it.across.toDouble() }.toFloat() / match.size
            var xx = 0f
            var xy = 0f
            for ((row, column) in match) {
                xx += (row - meanX) * (row - meanX)
                xy += (row - meanX) * (column - meanY)
            }
            val slope = xy / xx
            return Line(slope, meanY - slope * meanX)
        }

        val left = side(true, false) ?: return null
        val top = side(false, false) ?: return null
        val right = side(true, true) ?: return null
        val bottom = side(false, true) ?: return null
        fun intersection(v: Line, h: Line): Corner {
            val x = (v.intercept + v.slope * h.intercept) / (1f - v.slope * h.slope)
            val y = h.intercept + h.slope * x
            return Corner(x / width, y / height)
        }
        val corners = listOf(
            intersection(left, top), intersection(right, top),
            intersection(right, bottom), intersection(left, bottom)
        )
        if (corners.any { it.x !in -.025f..1.025f || it.y !in -.025f..1.025f }) return null
        val crop = Crop(corners.map(Corner::bounded))
        if (!crop.isValid()) return null
        if (strict && !strongBorder(crop.points, lum, width, height)) return null
        return crop
    }

    /** Batch edits need stronger evidence than a preview the user is inspecting directly.
     * Reject small labels, clipping and isolated interior lines masquerading as borders. */
    private fun strongBorder(points: List<Corner>, light: IntArray, w: Int, h: Int): Boolean {
        var area = 0f
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % 4]
            area += a.x * b.y - a.y * b.x
            val dx = (b.x - a.x) * w
            val dy = (b.y - a.y) * h
            val factor = minOf(w, h) * .021f / kotlin.math.hypot(dx, dy)
            val nx = -dy * factor
            val ny = dx * factor
            fun sample(x: Float, y: Float): Int? {
                val ix = x.roundToInt()
                val iy = y.roundToInt()
                return if (ix in 0 until w && iy in 0 until h) light[iy * w + ix] else null
            }
            var visible = 0
            for (k in 1..15) {
                val x = a.x * w + dx * (k / 16f)
                val y = a.y * h + dy * (k / 16f)
                val inside = sample(x + nx, y + ny) ?: continue
                val outside = sample(x - nx, y - ny) ?: continue
                if (inside - outside >= 22) visible++
            }
            if (visible < 10) return false
        }
        return area / 2f in 0.3f..0.96f
    }
}

internal fun luma(color: Int): Int =
    ((color shr 16 and 255) * 77 + (color shr 8 and 255) * 150 + (color and 255) * 29) shr 8
