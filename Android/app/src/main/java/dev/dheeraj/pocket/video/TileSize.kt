package dev.dheeraj.pocket.video

import kotlin.math.ceil
import kotlin.math.max

/**
 * Ask for a box big enough to crop a cell from the movie at the display's actual density.
 * A square bound works whether the Android decoder rotates before or after downsampling.
 * The edge cap keeps extreme panoramas and corrupt aspect ratios bounded.
 */
internal fun stripDecodeEdge(width: Int, height: Int, cellWidth: Int, cellHeight: Int): Int {
    val w = width.coerceAtLeast(1)
    val h = height.coerceAtLeast(1)
    val cover = max(cellWidth.toDouble() / w, cellHeight.toDouble() / h)
    return ceil(max(w, h) * cover.coerceIn(0.0, 1.0)).toInt().coerceIn(1, 768)
}
