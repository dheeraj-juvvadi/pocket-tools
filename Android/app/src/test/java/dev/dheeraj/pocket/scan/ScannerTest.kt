package dev.dheeraj.pocket.scan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.util.Locale
import kotlin.random.Random

class ScannerTest {
    @Test fun allExifOrientationsMapTheDisplayedTopLeftBackToItsSourceCorner() {
        val expected = listOf(
            Corner(0f, 0f), Corner(1f, 0f), Corner(1f, 1f), Corner(0f, 1f),
            Corner(0f, 0f), Corner(0f, 1f), Corner(1f, 1f), Corner(1f, 0f)
        )
        for (orientation in 1..8) {
            val page = ScanPage("page", orientation)
            val transform = page.projection(480, 640, 640)
            assertEquals(if (orientation > 4) 640 else 480, transform.width)
            assertEquals(if (orientation > 4) 480 else 640, transform.height)
            for (turns in 0..3) {
                val point = Corner(0f, 0f)
                var rotated = point
                repeat(turns) { rotated = rotated.clockwise() }
                assertEquals(expected[orientation - 1], rotated.toSource(turns, orientation))
            }
        }
    }

    @Test fun rotationsPreserveTheChosenDocumentAndScaleWithoutUpsampling() {
        val original = ScanPage("source", 1, crop = Crop.Full.move(0, Corner(.12f, .17f)).move(3, Corner(.15f, .92f)))
        val first = original.projection(4096, 3072, 2048)
        val next = original.rotate().projection(4096, 3072, 2048)
        assertEquals(2048, first.width)
        assertEquals(first.width, next.height)
        assertEquals(first.height, next.width)
        assertEquals(4096 * .15f, next.source[0], .001f)
        assertEquals(3072 * .92f, next.source[1], .001f)
        var page = original
        repeat(4) { page = page.rotate() }
        assertArrayEquals(first.source, page.projection(4096, 3072, 2048).source, .001f)
        assertEquals(96, ScanPage("small", 1).projection(96, 32, 2048).width)
    }

    @Test fun cornerMotionIsBoundedAndRejectsFoldedAndDegenerateShapes() {
        assertEquals(Crop.Full, Crop.Full.move(0, Corner(-30f, -.7f)))
        assertEquals(Crop.Full, Crop.Full.move(0, Corner(.9f, .9f)))
        assertEquals(Crop.Full, Crop.Full.move(1, Corner(.01f, .01f)))
        assertFalse(Crop(listOf(Corner(0f, 0f))).isValid())
        assertFalse(Crop(List(4) { Corner(.3f, .3f) }).isValid())
        val rng = Random(12)
        var shape = Crop.Full
        repeat(5000) {
            shape = shape.move(rng.nextInt(4), Corner(rng.nextFloat() * 1.2f - .1f, rng.nextFloat() * 1.2f - .1f))
            assertTrue(shape.isValid())
        }
    }

    @Test fun offlineDetectionHandlesPerspectiveNoiseAndPrintedText() {
        val width = 240
        val height = 320
        val rng = Random(19)
        val colors = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val paper = x >= 18 + .06 * y && x < 217 - .04 * y &&
                y >= 21 + .07 * x && y < 299 - .03 * x
            val printed = x in 50..183 && y in 48..266 && y % 16 < 4
            val lum = (if (paper && !printed) 218 else 44) + rng.nextInt(-9, 9)
            -0x1000000 or (lum * 0x10101)
        }
        val edges = DocumentEdges.find(width, height, colors)
        assertNotNull(edges)
        assertEquals(edges, DocumentEdges.find(width, height, colors, strict = true))
        val corners = requireNotNull(edges).points
        assertEquals(19.34f, corners[0].x * width, 2f)
        assertEquals(22.35f, corners[0].y * height, 2f)
        assertEquals(205.3f, corners[2].x * width, 2f)
        assertEquals(292.8f, corners[2].y * height, 2f)
    }

    @Test fun offlineDetectionDoesNotInventEdgesOnBlankMissingOrSmallInputs() {
        assertNull(DocumentEdges.find(240, 320, IntArray(240 * 320) { -1 }))
        assertNull(DocumentEdges.find(100, 80, IntArray(4)))
        assertNull(DocumentEdges.find(16, 16, IntArray(256)))
        val image = IntArray(150 * 180) { if (it % 150 < 50) -1 else -0x1000000 }
        assertNull(DocumentEdges.find(150, 180, image))
    }

    @Test fun batchDetectionRejectsSmallLabelsAndInteriorBlackFrames() {
        val dimensions = 256
        val sheet = IntArray(dimensions * dimensions) { p ->
            val x = p % dimensions
            val y = p / dimensions
            if (x in 75 until 181 && y in 72 until 184) -1 else -0x1000000
        }
        assertNotNull(DocumentEdges.find(dimensions, dimensions, sheet))
        assertNull(DocumentEdges.find(dimensions, dimensions, sheet, strict = true))
        val framed = IntArray(dimensions * dimensions) { p ->
            val x = p % dimensions
            val y = p / dimensions
            val edge = x in 30..225 && y in 30..225 && (x !in 32..223 || y !in 32..223)
            if (edge) -0x1000000 else -1
        }
        assertNull(DocumentEdges.find(dimensions, dimensions, framed, strict = true))
    }

    @Test fun localPaperCorrectionRemovesUnevenLightingAndPreservesInk() {
        val w = 160
        val h = 128
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val value = if (i / w == 54) 27 else 130 + x * 100 / w
            -0x1000000 or (value * 0x10101)
        }
        val tone = ToneMap(pixels, w, h)
        fun row(y: Int, finish: Finish): IntArray {
            val line = pixels.copyOfRange(w * y, w * (y + 1))
            tone.apply(line, y, h, finish)
            return line
        }
        assertTrue(row(3, Finish.Paper).all { luma(it) >= 242 })
        assertTrue(row(54, Finish.Ink).all { it == -0x1000000 })
        assertTrue(row(3, Finish.Ink).all { it == -1 })
        assertTrue(row(54, Finish.Grey).all { luma(it) < 60 })
        assertArrayEquals(pixels.copyOfRange(0, w), row(0, Finish.Original))
    }

    @Test fun inkKeepsSaturatedRedStampsReadableOnWhitePaper() {
        val w = 180
        val h = 250
        val sample = IntArray(w * h) { i ->
            if (i % w in 9..78 && i / w in 12..115) 0xffff0000.toInt() else -1
        }
        val row = sample.copyOfRange(62 * w, 63 * w)
        ToneMap(sample, w, h).apply(row, 62, h, Finish.Ink)
        assertEquals(-0x1000000, row[45])
        assertEquals(-1, row[128])
    }

    @Test fun pageOrderDuplicatesAndSelectionSurviveRestoration() {
        val base = ScanBook().append(listOf("front", "insert", "back").map { ScanPage(it, 1) })
        val reordered = base.move(2, 1)
        assertEquals(listOf("front", "back", "insert"), reordered.pages.map { it.source })
        assertEquals("back", reordered.current?.source)
        val duplicate = reordered.duplicateCurrent()
        assertEquals(4, duplicate.pages.map { it.key }.distinct().size)
        assertEquals(2, duplicate.selected)
        val changed = duplicate.update(duplicate.current!!.rotate())
        assertEquals(0, changed.pages[1].turns)
        assertEquals(1, changed.pages[2].turns)
        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).use { stream -> stream.writeObject(changed) } }
        val restored = ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as ScanBook }
        assertEquals(changed, restored)
        assertEquals(reordered.pages, restored.removeCurrent().pages)
        assertEquals(2, restored.removeCurrent().removeCurrent().pages.size)
        assertEquals(base, base.move(0, -1))
        assertTrue(ScanBook().removeCurrent().pages.isEmpty())
    }

    @Test fun pageLimitsCannotBeExceededByBulkImportOrCopy() {
        val book = ScanBook().append(List(MAX_SCAN_PAGES + 4) { ScanPage(it.toString(), 1) })
        assertEquals(MAX_SCAN_PAGES, book.pages.size)
        assertEquals(0, book.remaining)
        assertEquals(book, book.duplicateCurrent())
        assertEquals(book, book.append(listOf(ScanPage("extra", 1))))
    }

    @Test fun pdfObjectOffsetsAndStreamLengthsCoverEveryByte() {
        val output = ByteArrayOutputStream()
        val pdf = ScanPdf(output, PaperSize.A4)
        val binary = ByteArray(3502) { (it % 251).toByte() }
        pdf.addPage(1400, 2000, listOf(TextLine("Invoice (A) ₹ 480", 50, 150, 450, 213))) {
            it.write(binary)
        }
        pdf.addPage(1800, 900) { it.write(binary, 47, 211) }
        pdf.finish()
        val bytes = output.toByteArray()
        val body = String(bytes, Charsets.ISO_8859_1)
        assertTrue(body.contains("/Count 2"))
        assertTrue(body.contains("/MediaBox [0 0 595 842]"))
        assertTrue(body.contains("/MediaBox [0 0 842 595]"))
        assertTrue(body.contains("/ToUnicode"))
        assertTrue(body.contains("3 Tr"))
        assertTrue(body.contains("<20B9>"))
        assertFalse(body.contains("(A)"))
        assertTrue(body.contains("\n3502\nendobj"))
        assertTrue(body.contains("\n211\nendobj"))
        val xrefStart = body.substringAfterLast("startxref\n").substringBefore("\n").toInt()
        val table = body.substring(xrefStart).lines()
        assertEquals("xref", table[0])
        val count = table[1].substringAfter("0 ").toInt()
        for (item in 1 until count) {
            val off = table[2 + item].take(10).toInt()
            assertTrue(body.startsWith("$item 0 obj\n", off))
        }
        val firstStream = body.indexOf("\nstream\n") + "\nstream\n".length
        assertArrayEquals(binary, bytes.copyOfRange(firstStream, firstStream + binary.size))
        assertTrue(body.endsWith("%%EOF\n"))
        assertThrows(IllegalStateException::class.java) { pdf.finish() }
    }

    @Test fun pdfHasNoTextLayerUnlessRequestedAndUsesPortableDecimalPoints() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val buffer = ByteArrayOutputStream()
            val writer = ScanPdf(buffer, PaperSize.Auto)
            writer.addPage(250, 500) { it.write(0xff) }
            writer.finish()
            val body = buffer.toString("ISO-8859-1")
            assertTrue(body.contains("/MediaBox [0 0 421 842]"))
            assertTrue(body.contains("421.0000 0 0 842.0000"))
            assertFalse(body.contains("/Font"))
        } finally {
            Locale.setDefault(old)
        }
        assertThrows(IllegalStateException::class.java) { ScanPdf(ByteArrayOutputStream(), PaperSize.Letter).finish() }
        assertThrows(IllegalStateException::class.java) {
            ScanPdf(ByteArrayOutputStream(), PaperSize.Auto).addPage(10, 10) {}
        }
    }
}
