package dev.dheeraj.pocket.extras

import java.io.InputStream
import java.io.OutputStream

internal enum class PhotoFormat(val mime: String, val extension: String) {
    Jpeg("image/jpeg", "jpg"), Png("image/png", "png"), WebP("image/webp", "webp");

    companion object {
        /** Reads the format from the first 12 bytes. Names and reported types are often wrong. */
        fun of(head: ByteArray): PhotoFormat? = when {
            head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> Jpeg
            head.size >= 8 && String(head, 1, 3, Charsets.ISO_8859_1) == "PNG" -> Png
            head.size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
                String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> WebP
            else -> null
        }
    }
}

/**
 * Removes metadata by copying a photo without the parts that hold it. Pixels are never decoded, so quality is
 * identical. Colour profiles stay because colours depend on them. Orientation is written back on its own.
 */
internal object MetadataCleaner {

    /** [orientation] is the EXIF value 1 to 8 that the photo must keep to look the same. */
    fun clean(format: PhotoFormat, input: InputStream, output: OutputStream, orientation: Int) = when (format) {
        PhotoFormat.Jpeg -> jpeg(input, output, orientation)
        PhotoFormat.Png -> png(input, output, orientation)
        PhotoFormat.WebP -> webp(input, output, orientation)
    }

    private fun jpeg(input: InputStream, output: OutputStream, orientation: Int) {
        if (input.next() != 0xFF || input.next() != 0xD8) throw damaged()
        output.write(byteArrayOf(-1, 0xD8.toByte()))
        var orientationPending = orientation in 2..8
        fun writeOrientation() {
            if (!orientationPending) return
            orientationPending = false
            val payload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + orientationBlock(orientation)
            output.write(byteArrayOf(-1, 0xE1.toByte()))
            output.be16(payload.size + 2)
            output.write(payload)
        }

        var marker = input.marker()
        while (true) {
            when (marker) {
                0xD9 -> {
                    // Anything after this belongs to a motion photo or an embedded second image.
                    output.write(byteArrayOf(-1, 0xD9.toByte()))
                    return
                }
                0x01, in 0xD0..0xD7 -> { output.write(0xFF); output.write(marker); marker = input.marker() }
                else -> {
                    val length = (input.next() shl 8) + input.next()
                    if (length < 2) throw damaged()
                    val payload = input.exactly(length - 2)
                    if (marker != 0xE0) writeOrientation()
                    if (keeps(marker, payload)) {
                        output.write(0xFF)
                        output.write(marker)
                        output.be16(length)
                        output.write(payload)
                    }
                    marker = if (marker == 0xDA) copyScan(input, output) else input.marker()
                }
            }
        }
    }

    private fun keeps(marker: Int, payload: ByteArray): Boolean {
        fun starts(text: String) = payload.size >= text.length && text.indices.all { payload[it].toInt() == text[it].code }
        return when (marker) {
            0xE0 -> starts("JFIF\u0000")
            0xE2 -> starts("ICC_PROFILE\u0000")
            0xEE -> starts("Adobe")
            in 0xE1..0xEF, 0xFE -> false
            else -> true
        }
    }

    /** Copies compressed image data and returns the marker that ends it. */
    private fun copyScan(input: InputStream, output: OutputStream): Int {
        while (true) {
            val value = input.read()
            if (value < 0) return 0xD9 // Truncated photos still open. Close them properly.
            if (value != 0xFF) { output.write(value); continue }
            var next = input.read()
            while (next == 0xFF) next = input.read()
            when (next) {
                -1 -> return 0xD9
                0x00, in 0xD0..0xD7 -> { output.write(0xFF); output.write(next) }
                else -> return next
            }
        }
    }

    private fun InputStream.marker(): Int {
        var value = next()
        while (value != 0xFF) value = next()
        while (value == 0xFF) value = next()
        return value
    }

    private fun png(input: InputStream, output: OutputStream, orientation: Int) {
        output.write(input.exactly(8))
        while (true) {
            val head = input.exactly(8)
            val length = be32(head, 0)
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            if (length < 0) throw damaged()
            if (type in PNG_METADATA) {
                input.skipExactly(length + 4L)
            } else {
                output.write(head)
                input.copyExactly(output, length + 4L)
            }
            if (type == "IHDR" && orientation in 2..8) {
                val chunk = "eXIf".toByteArray(Charsets.ISO_8859_1) + orientationBlock(orientation)
                output.be32(chunk.size - 4)
                output.write(chunk)
                output.be32(java.util.zip.CRC32().apply { update(chunk) }.value.toInt())
            }
            if (type == "IEND") return
        }
    }

    private fun webp(input: InputStream, output: OutputStream, orientation: Int) {
        val head = input.exactly(12)
        val declared = le32(head, 4).toLong() and 0xFFFFFFFFL
        val kept = ArrayList<Pair<ByteArray, ByteArray>>()
        var left = declared - 4
        var size = 4L
        while (left >= 8) {
            val chunk = input.exactly(8)
            val length = le32(chunk, 4)
            if (length < 0 || length > left) throw damaged()
            val padded = length + (length and 1)
            val body = input.exactly(length)
            if (length and 1 == 1) input.read()
            left -= 8 + padded
            when (String(chunk, 0, 4, Charsets.ISO_8859_1)) {
                "EXIF", "XMP " -> continue
                // Bits 2 and 3 announce XMP and EXIF chunks.
                "VP8X" -> body[0] = (body[0].toInt() and 0x0C.inv()).toByte()
            }
            kept += chunk to body
            size += 8 + padded
        }
        val extended = kept.firstOrNull()?.takeIf { String(it.first, 0, 4, Charsets.ISO_8859_1) == "VP8X" }
        if (orientation in 2..8 && extended != null) {
            val exif = orientationBlock(orientation)
            val chunk = "EXIF".toByteArray(Charsets.ISO_8859_1) + ByteArray(4) { (exif.size shr (8 * it)).toByte() }
            extended.second[0] = (extended.second[0].toInt() or 0x08).toByte()
            kept += chunk to exif
            size += 8 + exif.size + (exif.size and 1)
        }
        output.write(head, 0, 4)
        for (shift in intArrayOf(0, 8, 16, 24)) output.write((size shr shift).toInt())
        output.write(head, 8, 4)
        for ((chunk, body) in kept) {
            output.write(chunk)
            output.write(body)
            if (body.size and 1 == 1) output.write(0)
        }
    }

    /** The smallest TIFF block that says how to turn the photo. */
    private fun orientationBlock(orientation: Int): ByteArray = byteArrayOf(
        'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8,
        0, 1,
        0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0,
        0, 0, 0, 0,
    )

    private val PNG_METADATA = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME", "caBX")

    private fun damaged() = ToolException("This photo is damaged and Pocket couldn't read it.")
    private fun InputStream.next(): Int = read().also { if (it < 0) throw damaged() }

    private fun InputStream.exactly(count: Int): ByteArray {
        // Grow with the data so a false length can't claim a huge block up front.
        val out = java.io.ByteArrayOutputStream(minOf(count, 64 * 1024))
        copyExactly(out, count.toLong())
        return out.toByteArray()
    }

    private fun InputStream.copyExactly(out: OutputStream, count: Long) {
        val buffer = ByteArray(32 * 1024)
        var left = count
        while (left > 0) {
            val read = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw damaged()
            out.write(buffer, 0, read)
            left -= read
        }
    }

    private fun InputStream.skipExactly(count: Long) = copyExactly(object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }, count)

    private fun OutputStream.be16(value: Int) { write(value shr 8); write(value) }
    private fun OutputStream.be32(value: Int) { be16(value ushr 16); be16(value) }
    private fun be32(b: ByteArray, at: Int) = (0..3).fold(0) { sum, i -> (sum shl 8) or (b[at + i].toInt() and 0xFF) }
    private fun le32(b: ByteArray, at: Int) = (3 downTo 0).fold(0) { sum, i -> (sum shl 8) or (b[at + i].toInt() and 0xFF) }
}

/** Facts from a JPEG header that decide whether it can go into a PDF untouched. */
internal class JpegInfo(val width: Int, val height: Int, val components: Int, val bits: Int) {
    companion object {
        fun read(input: InputStream): JpegInfo? {
            if (input.read() != 0xFF || input.read() != 0xD8) return null
            while (true) {
                var marker = input.read()
                while (marker == 0xFF) marker = input.read()
                if (marker < 0) return null
                if (marker == 0x01 || marker in 0xD0..0xD8) continue
                if (marker == 0xD9 || marker == 0xDA) return null
                val length = (input.read() shl 8) or input.read()
                if (length < 2) return null
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    val body = IntArray(6) { input.read() }
                    if (body.any { it < 0 }) return null
                    return JpegInfo((body[3] shl 8) or body[4], (body[1] shl 8) or body[2], body[5], body[0])
                }
                repeat(length - 2) { if (input.read() < 0) return null }
            }
        }
    }
}
