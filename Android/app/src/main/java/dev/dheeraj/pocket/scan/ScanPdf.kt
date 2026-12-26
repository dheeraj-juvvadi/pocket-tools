package dev.dheeraj.pocket.scan

import java.io.OutputStream
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class PaperSize(val label: String, val shortSide: Int, val longSide: Int) {
    Auto("Fit image", 0, 842),
    A4("A4", 595, 842),
    Letter("Letter", 612, 792)
}

/** Pixel bounds in the same already projected image that will be written to the page. */
internal data class TextLine(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * A streaming PDF writer for opaque JPEG scans. Each image length follows its data in a
 * separate PDF object, so Bitmap.compress can write directly into a non-seekable stream.
 * Memory retained between pages is limited to the object offsets and page object numbers.
 */
internal class ScanPdf(output: OutputStream, private val paper: PaperSize) {
    private class Counted(private val destination: OutputStream) : OutputStream() {
        var count: Long = 0
            private set

        override fun write(b: Int) {
            destination.write(b)
            count++
        }

        override fun write(bytes: ByteArray, off: Int, len: Int) {
            destination.write(bytes, off, len)
            count += len
        }

        override fun flush() = destination.flush()
    }

    private val sink = Counted(output)
    private val offsets = arrayListOf(0L)
    private val pages = mutableListOf<Int>()
    private fun reserve(): Int = offsets.size.also { offsets.add(-1L) }
    private val catalogId = reserve()
    private val treeId = reserve()
    private val fontId by lazy { reserve() }
    private val extendedCharacters = linkedMapOf<Int, Int>()
    private var hasText = false
    private var closed = false

    init {
        write("%PDF-1.5\n%\u00e2\u00e3\u00cf\u00d3\n")
    }

    private fun write(ascii: String) = sink.write(ascii.toByteArray(Charsets.ISO_8859_1))

    private fun start(id: Int) {
        check(offsets[id] < 0)
        offsets[id] = sink.count
        write("$id 0 obj\n")
    }

    private fun emit(id: Int, body: String) {
        start(id)
        write("$body\nendobj\n")
    }

    fun addPage(
        width: Int,
        height: Int,
        lines: List<TextLine> = emptyList(),
        encodeJpeg: (OutputStream) -> Unit
    ) {
        check(!closed)
        require(width > 0 && height > 0)
        val pageId = reserve()
        val imageId = reserve()
        val lengthId = reserve()
        val contentId = reserve()
        pages.add(pageId)
        val landscape = width > height
        val short = if (paper == PaperSize.Auto) {
            (paper.longSide.toDouble() * min(width, height) / maxOf(width, height))
                .roundToInt().coerceAtLeast(1)
        } else paper.shortSide
        val pageWidth = if (landscape) paper.longSide else short
        val pageHeight = if (landscape) short else paper.longSide
        val scale = min(pageWidth.toDouble() / width, pageHeight.toDouble() / height)
        val drawWidth = scale * width
        val drawHeight = scale * height
        val x = (pageWidth - drawWidth) / 2.0
        val y = (pageHeight - drawHeight) / 2.0

        val font = if (lines.isEmpty()) "" else {
            hasText = true
            "/Font << /F0 $fontId 0 R >>"
        }
        emit(
            pageId, "<< /Type /Page /Parent $treeId 0 R /MediaBox [0 0 $pageWidth $pageHeight] " +
                "/Resources << /XObject << /Scan $imageId 0 R >> $font >> /Contents $contentId 0 R >>"
        )
        start(imageId)
        write(
            "<< /Type /XObject /Subtype /Image /Width $width /Height $height " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $lengthId 0 R >>\nstream\n"
        )
        val before = sink.count
        encodeJpeg(sink)
        val bytes = sink.count - before
        check(bytes > 0) { "Empty JPEG" }
        write("\nendstream\nendobj\n")
        emit(lengthId, bytes.toString())

        val content = buildString {
            append("q\n${decimal(drawWidth)} 0 0 ${decimal(drawHeight)} ${decimal(x)} ${decimal(y)} cm\n/Scan Do\nQ\n")
            if (lines.isNotEmpty()) {
                append("BT\n/F0 1 Tf\n3 Tr\n")
                for ((raw, l, t, r, b) in lines) {
                    val text = raw.trim().replace(controlChars, " ")
                    val left = l.coerceIn(0, width)
                    val top = t.coerceIn(0, height)
                    val right = r.coerceIn(0, width)
                    val bottom = b.coerceIn(0, height)
                    if (text.isEmpty() || left >= right || top >= bottom) continue
                    // Courier is a standard PDF font with a fixed 600/1000 advance. Rendering
                    // mode 3 keeps the physical scan visible under a selectable text layer.
                    val encoded = encode(text)
                    val sx = scale * (right - left) / (encoded.size * 0.6)
                    val sy = scale * (bottom - top)
                    val bx = x + scale * left
                    val by = pageHeight - y - scale * bottom + sy * .16
                    val unicode = text.any { it.code > 126 }
                    if (unicode) append("/Span << /ActualText <FEFF${hex(text.toByteArray(Charsets.UTF_16BE))}> >> BDC\n")
                    append("${decimal(sx)} 0 0 ${decimal(sy)} ${decimal(bx)} ${decimal(by)} Tm <${hex(encoded)}> Tj\n")
                    if (unicode) append("EMC\n")
                }
                append("ET\n")
            }
        }
        start(contentId)
        write("<< /Length ${content.length} >>\nstream\n${content}endstream\nendobj\n")
    }

    fun finish() {
        check(!closed)
        check(pages.isNotEmpty())
        closed = true
        emit(catalogId, "<< /Type /Catalog /Pages $treeId 0 R >>")
        val kids = pages.joinToString(" ") { "$it 0 R" }
        emit(treeId, "<< /Type /Pages /Count ${pages.size} /Kids [$kids] >>")
        if (hasText) {
            val mapId = reserve()
            val unicodeMap = buildString {
                append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
                append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
                append("/CMapName /PocketText def\n/CMapType 2 def\n")
                append("1 begincodespacerange\n<00> <FF>\nendcodespacerange\n")
                append("1 beginbfrange\n<20> <7E> <0020>\nendbfrange\n")
                for (batch in extendedCharacters.entries.chunked(100)) {
                    append("${batch.size} beginbfchar\n")
                    for ((point, byte) in batch) {
                        val chars = String(Character.toChars(point)).toByteArray(Charsets.UTF_16BE)
                        append("<${hex(byteArrayOf(byte.toByte()))}> <${hex(chars)}>\n")
                    }
                    append("endbfchar\n")
                }
                append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
            }
            emit(mapId, "<< /Length ${unicodeMap.length} >>\nstream\n${unicodeMap}endstream")
            emit(fontId, "<< /Type /Font /Subtype /Type1 /BaseFont /Courier /Encoding /WinAnsiEncoding /ToUnicode $mapId 0 R >>")
        }
        val xref = sink.count
        write("xref\n0 ${offsets.size}\n0000000000 65535 f \n")
        for (number in 1 until offsets.size) {
            val offset = offsets[number]
            check(offset in 1..9_999_999_999L)
            write("${offset.toString().padStart(10, '0')} 00000 n \n")
        }
        write("trailer\n<< /Size ${offsets.size} /Root $catalogId 0 R >>\nstartxref\n$xref\n%%EOF\n")
        sink.flush()
    }

    private fun encode(value: String): ByteArray {
        val data = ByteArray(value.length)
        var count = 0
        var index = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            index += Character.charCount(point)
            val byte = when {
                point in 32..126 -> point
                point in extendedCharacters -> extendedCharacters.getValue(point)
                extendedCharacters.size < 128 -> (128 + extendedCharacters.size).also { extendedCharacters[point] = it }
                else -> 63
            }
            data[count++] = byte.toByte()
        }
        return if (count == data.size) data else data.copyOf(count)
    }

    private companion object {
        val controlChars = Regex("[\\p{Cc}]+")
        const val alphabet = "0123456789ABCDEF"
        fun decimal(n: Double) = String.format(Locale.ROOT, "%.4f", n)
        fun hex(bytes: ByteArray) = buildString(bytes.size * 2) {
            for (v in bytes) {
                append(alphabet[(v.toInt() ushr 4) and 15])
                append(alphabet[v.toInt() and 15])
            }
        }
    }
}
