package dev.dheeraj.pocket.extras

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

class MetadataCleanerTest {
    private fun clean(format: PhotoFormat, bytes: ByteArray, orientation: Int = 1) =
        ByteArrayOutputStream().also { MetadataCleaner.clean(format, bytes.inputStream(), it, orientation) }.toByteArray()

    private fun segment(marker: Int, text: String) =
        byteArrayOf(-1, marker.toByte(), ((text.length + 2) shr 8).toByte(), (text.length + 2).toByte()) +
            text.toByteArray(Charsets.ISO_8859_1)

    private fun ByteArray.text() = String(this, Charsets.ISO_8859_1)

    private val start = byteArrayOf(-1, 0xD8.toByte())
    private val end = byteArrayOf(-1, 0xD9.toByte())
    // Includes a stuffed FF and a restart marker, which are image data and must survive.
    private val scan = byteArrayOf(1, 2, -1, 0, 3, -1, 0xD0.toByte(), 4)

    @Test fun jpegLosesDetailsAndKeepsPixels() {
        val kept = segment(0xE0, "JFIF\u0000data") + segment(0xE2, "ICC_PROFILE\u0000profile") + segment(0xDB, "tables")
        val image = segment(0xDA, "head") + scan
        val dirty = start + segment(0xE0, "JFIF\u0000data") + segment(0xE1, "Exif\u0000\u0000GPS") +
            segment(0xE2, "ICC_PROFILE\u0000profile") + segment(0xE2, "MPF\u0000x") + segment(0xED, "Photoshop") +
            segment(0xEB, "JP c2pa") + segment(0xFE, "comment") + segment(0xDB, "tables") + image + end +
            "MotionPhoto_Data".toByteArray()
        assertArrayEquals(start + kept + image + end, clean(PhotoFormat.Jpeg, dirty))
    }

    @Test fun jpegKeepsOrientationAlone() {
        val dirty = start + segment(0xE1, "Exif\u0000\u0000GPS") + segment(0xDA, "h") + scan + end
        val result = clean(PhotoFormat.Jpeg, dirty, orientation = 6)
        assertTrue("Exif" in result.text())
        assertFalse("GPS" in result.text())
        assertEquals(36, result.size - (start + segment(0xDA, "h") + scan + end).size)
    }

    @Test fun progressiveJpegKeepsEveryScan() {
        val image = segment(0xDA, "one") + scan + segment(0xC4, "table") + segment(0xDA, "two") + scan
        assertArrayEquals(start + image + end, clean(PhotoFormat.Jpeg, start + image + end))
    }

    private fun chunk(type: String, body: String): ByteArray {
        val data = (type + body).toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(data) }.value
        fun be(value: Long) = ByteArray(4) { (value shr (24 - 8 * it)).toByte() }
        return be(body.length.toLong()) + data + be(crc)
    }

    @Test fun pngLosesTextAndExif() {
        val head = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        val tail = chunk("iCCP", "p") + chunk("IDAT", "pixels") + chunk("IEND", "")
        val dirty = head + chunk("IHDR", "h") + chunk("tEXt", "secret") + chunk("eXIf", "GPS") + tail + "extra".toByteArray()
        assertArrayEquals(head + chunk("IHDR", "h") + tail, clean(PhotoFormat.Png, dirty))
        assertTrue("eXIf" in clean(PhotoFormat.Png, dirty, 3).text())
    }

    @Test fun webpLosesExifAndClearsFlags() {
        fun part(type: String, body: ByteArray) =
            type.toByteArray() + byteArrayOf(body.size.toByte(), 0, 0, 0) + body + ByteArray(body.size and 1)
        fun file(body: ByteArray) = "RIFF".toByteArray() + byteArrayOf((body.size + 4).toByte(), 0, 0, 0) + "WEBP".toByteArray() + body
        val dirty = file(part("VP8X", byteArrayOf(0x2C, 0, 0, 0)) + part("VP8 ", ByteArray(5) { 7 }) +
            part("EXIF", ByteArray(6)) + part("XMP ", ByteArray(3)))
        assertArrayEquals(
            file(part("VP8X", byteArrayOf(0x20, 0, 0, 0)) + part("VP8 ", ByteArray(5) { 7 })),
            clean(PhotoFormat.WebP, dirty),
        )
    }

    @Test fun damagedInputIsReported() {
        assertThrows(ToolException::class.java) { clean(PhotoFormat.Jpeg, start) }
        assertThrows(ToolException::class.java) { clean(PhotoFormat.Png, ByteArray(8) + byteArrayOf(127, -1, -1, -1, 73)) }
        // Lying about a length must not allocate it.
        assertThrows(ToolException::class.java) { clean(PhotoFormat.Png, ByteArray(8) + byteArrayOf(127, -1, -1, -1) + "IDAT".toByteArray()) }
    }

    @Test fun jpegHeaderFacts() {
        val frame = byteArrayOf(-1, 0xC2.toByte(), 0, 11, 8, 0x0B, 0xB8.toByte(), 0x0F, 0xA0.toByte(), 3, 0, 0, 0)
        val info = JpegInfo.read((start + segment(0xE1, "Exif") + frame).inputStream())!!
        assertEquals(listOf(4000, 3000, 3, 8), listOf(info.width, info.height, info.components, info.bits))
        assertEquals(null, JpegInfo.read("no".byteInputStream()))
    }
}
