package dev.dheeraj.pocket.scan

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.abs

internal data class FrameSize(val width: Int, val height: Int) {
    val ratio get() = width.toFloat() / height
    val pixels get() = width.toLong() * height

    fun aspect(rotation: Int) = if (rotation % 180 == 0) ratio else 1f / ratio
}

internal data class CameraFrames(val preview: FrameSize, val output: FrameSize) {
    companion object {
        /** Match the still and viewfinder. Keep both QR streams at preview resolution. */
        fun choose(previews: List<FrameSize>, outputs: List<FrameSize>, pairing: Boolean): CameraFrames {
            fun List<FrameSize>.previewSizes() =
                filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { this }
            val preview = previews.previewSizes()
            val images = if (pairing) outputs.previewSizes() else
                outputs.filter { it.pixels in 3_000_000L..13_000_000L }.ifEmpty { outputs }
            // Larger photos are downsampled by the PDF editor. Prefer a full 4:3 page.
            val target = if (pairing) 1_228_800L else 6_000_000L
            val output = images.minBy { size ->
                val scale = size.pixels.toDouble() / target
                val mismatch = if (preview.any { abs(it.ratio - size.ratio) < .02f }) 0 else 1
                abs(1 - scale) + abs(size.ratio - 4f / 3f) + mismatch
            }
            return CameraFrames(preview.minBy {
                8 * abs(it.ratio - output.ratio) + abs(1 - it.pixels / 1_228_800f)
            }, output)
        }
    }
}

internal fun imageRotation(sensor: Int, display: Int, front: Boolean): Int =
    (sensor + (if (front) display else -display) + 360) % 360

/** YUV_420_888's first plane has one luminance byte per pixel and may have padded rows.
 * Read it directly. No bitmaps, saved photos or Play services module are needed for pairing. */
internal class PairingDecoder {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    fun read(bytes: ByteArray, width: Int, height: Int, rowStride: Int): String? {
        if (width <= 0 || height <= 0 || rowStride < width ||
            (height - 1L) * rowStride + width > bytes.size) return null
        val frame = PlanarYUVLuminanceSource(bytes, rowStride, height, 0, 0, width, height, false)
        for (inverted in listOf(false, true)) {
            try {
                val binary = BinaryBitmap(HybridBinarizer(if (inverted) frame.invert() else frame))
                return reader.decode(binary, hints).text.takeIf {
                    it.length <= 768 && it.startsWith("pocket-sift:")
                }
            } catch (_: ReaderException) {
                // Most preview frames do not yet contain a readable code.
            }
        }
        return null
    }
}
