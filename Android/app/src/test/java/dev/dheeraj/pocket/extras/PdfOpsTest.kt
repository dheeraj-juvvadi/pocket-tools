package dev.dheeraj.pocket.extras

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException

class PdfOpsTest {
    @get:Rule val folder = TemporaryFolder()
    private val quiet = Steps { _, _ -> }

    /** A classic PDF with one line of text per page, inherited page attributes and a named link to the last page. */
    private fun sample(name: String, pages: Int, field: String? = null, breakXref: Boolean = false): File {
        val out = ByteArrayOutputStream()
        val offsets = ArrayList<Int>()
        fun obj(body: String) {
            offsets += out.size()
            out.ascii("${offsets.size} 0 obj\n$body\nendobj\n")
        }
        out.ascii("%PDF-1.4\n")
        val firstPage = 5
        val form = if (field != null) "/AcroForm<</Fields[${firstPage + pages * 2} 0 R]/DA(/F1 12 Tf)/DR<</Font<</F1 3 0 R>>>>>>" else ""
        obj("<</Type/Catalog/Pages 2 0 R/Dests<</last[${firstPage + (pages - 1) * 2} 0 R/Fit]>>$form>>")
        val kids = (0 until pages).joinToString(" ") { "${firstPage + it * 2} 0 R" }
        obj("<</Type/Pages/Kids[$kids]/Count $pages/MediaBox[0 0 300 400]/Rotate 90/Resources<</Font<</F1 3 0 R>>>>>>")
        obj("<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>")
        obj("<</Title(Sample \\(one\\)\\r)>>")
        for (i in 0 until pages) {
            val annots = buildList {
                if (i == 0) add("<</Type/Annot/Subtype/Link/Rect[0 0 9 9]/Dest/last>>")
                if (i == 0 && field != null) add("${firstPage + pages * 2} 0 R")
            }.joinToString(" ")
            obj("<</Type/Page/Parent 2 0 R/Contents ${firstPage + i * 2 + 1} 0 R/Annots[$annots]>>")
            val text = "BT /F1 24 Tf 20 200 Td ($name page ${i + 1}) Tj ET"
            obj("<</Length ${text.length}>>stream\n$text\nendstream")
        }
        if (field != null) {
            obj("<</Type/Annot/Subtype/Widget/FT/Tx/T($field)/V(x)/Rect[9 9 99 30]/P $firstPage 0 R>>")
        }
        val xref = out.size()
        out.ascii("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { out.ascii("%010d 00000 n \n".format(if (breakXref) it + 7 else it)) }
        out.ascii("trailer<</Size ${offsets.size + 1}/Root 1 0 R/Info 4 0 R>>\nstartxref\n$xref\n%%EOF\n")
        return folder.newFile("$name.pdf").apply { writeBytes(out.toByteArray()) }
    }

    private fun PdfFile.pageText(page: Int): String {
        val content = resolve(pages[page].dict["Contents"]) as PdfStream
        return String(decode(content, 1 shl 20)).substringAfter('(').substringBefore(')')
    }

    private fun PdfFile.texts() = pages.indices.map { pageText(it) }

    @Test fun addingInkPreservesTextWidgetsPageRotationAndLinks() {
        val src = sample("Doc", 3, field = "Reference")
        val target = folder.newFile()
        val pen = Handwriting.normalize(listOf(listOf(InkPoint(3f,5f), InkPoint(25f,19f), InkPoint(66f,1f))))!!
        val mark = InkMark(pen, Region(.32f, .55f, .70f, .78f), InkColour.Blue)
        PdfFile(src).use { original -> PdfOps.sign(original, 0, mark, target, quiet) }
        PdfFile(target).use { pdf ->
            assertEquals(3, pdf.pages.size)
            val form = pdf.resolve(pdf.catalog["AcroForm"]) as PdfDict
            val fields = (pdf.resolve(form["Fields"]) as PdfArray).items
            val markedPage = pdf.pages[0]
            val annotations = (pdf.resolve(markedPage.dict["Annots"]) as PdfArray).items
            assertTrue(fields.single() in annotations)
            assertEquals("last", ((pdf.resolve(annotations[0]) as PdfDict)["Dest"] as PdfName).value)
            val contents = (pdf.resolve(markedPage.dict["Contents"]) as PdfArray).items
                .map { pdf.decode(pdf.resolve(it) as PdfStream, 10000).toString(Charsets.US_ASCII) }
            assertEquals(3, contents.size)
            assertTrue(contents[1].contains("(Doc page 1)"))
            assertTrue(contents[2].contains(" RG"))
            assertTrue(contents[2].contains(" m"))
            assertEquals(90, markedPage.rotation)
            assertEquals("Doc page 3", pdf.pageText(2))
        }
        // A second signature is appended to an existing array of content streams.
        val twice = folder.newFile()
        PdfFile(target).use { pdf -> PdfOps.sign(pdf, 0, mark, twice, quiet) }
        PdfFile(twice).use { pdf ->
            assertEquals(5, (pdf.resolve(pdf.pages[0].dict["Contents"]) as PdfArray).items.size)
        }
    }

    @Test fun inkPlacementAccountsForAllRotationsAndOffsetCropOrigins() {
        val expected = listOf(85.0 to 300.0, 100.0 to 120.0, 235.0 to 140.0, 220.0 to 320.0)
        for ((turn, result) in expected.withIndex()) {
            val space = PageSpace(10.0,20.0,300.0,400.0,turn * 90)
            assertEquals(result, space.xy(.25,.3))
        }
        assertEquals(null, Handwriting.normalize(emptyList()))
        assertEquals(null, Handwriting.normalize(listOf(listOf(InkPoint(0f,1f)))))
        val script = Handwriting.normalize(listOf(listOf(InkPoint(0f,10f), InkPoint(80f,40f))))!!
        val mark = InkMark(script, Region(.15f, .35f, .65f, .55f), InkColour.Black).scale(.7f,.48f)
        assertEquals(script.aspect, mark.box.width * .7f / mark.box.height, .0001f)
    }

    @Test fun mergeKeepsOrderTextAndPageAttributes() {
        val a = sample("A", 2)
        val b = sample("B", 3)
        val target = folder.newFile()
        PdfFile(a).use { first ->
            PdfFile(b).use { second -> PdfOps.merge(listOf(second to "b", first to "a"), target, quiet) }
        }
        PdfFile(target).use { pdf ->
            assertEquals(listOf("B page 1", "B page 2", "B page 3", "A page 1", "A page 2"), pdf.texts())
            assertTrue(pdf.pages.all { it.rotation == 90 })
            assertEquals(4, (pdf.pages[4].dict["MediaBox"] as PdfArray).items.size)
            val outline = pdf.resolve(pdf.catalog["Outlines"]) as PdfDict
            val last = pdf.resolve(outline["Last"]) as PdfDict
            assertEquals("a", String((last["Title"] as PdfString).bytes))
            assertEquals(pdf.pages[3].ref, (last["Dest"] as PdfArray).items[0])
        }
    }

    @Test fun mergedFormsKeepSeparateFields() {
        val target = folder.newFile()
        PdfFile(sample("A", 1, field = "name")).use { a ->
            PdfFile(sample("B", 1, field = "name")).use { b ->
                PdfOps.merge(listOf(a to "a", b to "b"), target, quiet)
            }
        }
        PdfFile(target).use { pdf ->
            val form = pdf.resolve(pdf.catalog["AcroForm"]) as PdfDict
            val fields = (form["Fields"] as PdfArray).items.map { pdf.resolve(it) as PdfDict }
            assertEquals(listOf("name", "name (2)"), fields.map { String((it["T"] as PdfString).bytes) })
            // The widget on the page and the form field stay the same object.
            val annots = (pdf.pages[1].dict["Annots"] as PdfArray).items
            assertTrue((form["Fields"] as PdfArray).items[1] in annots)
        }
    }

    @Test fun selectReordersRotatesAndFollowsLinks() {
        val target = folder.newFile()
        PdfFile(sample("A", 4)).use {
            PdfOps.select(it, listOf(PagePick(3, 90), PagePick(0, -90)), target, false, quiet)
        }
        PdfFile(target).use { pdf ->
            assertEquals(listOf("A page 4", "A page 1"), pdf.texts())
            assertEquals(listOf(180, 0), pdf.pages.map { it.rotation })
            val link = (pdf.pages[1].dict["Annots"] as PdfArray).items[0] as PdfDict
            assertEquals(pdf.pages[0].ref, (link["Dest"] as PdfArray).items[0])
        }
    }

    @Test fun linkToRemovedPageDoesNotBringItBack() {
        val target = folder.newFile()
        PdfFile(sample("A", 4)).use { PdfOps.select(it, listOf(PagePick(0)), target, false, quiet) }
        PdfFile(target).use { pdf ->
            assertEquals(1, pdf.pages.size)
            val link = (pdf.pages[0].dict["Annots"] as PdfArray).items[0] as PdfDict
            assertEquals(PdfNull, (link["Dest"] as PdfArray).items[0])
        }
        assertFalse(String(target.readBytes(), Charsets.ISO_8859_1).contains("A page 4"))
    }

    @Test fun repairsWrongXref() {
        PdfFile(sample("A", 3, breakXref = true)).use { assertEquals(3, it.texts().size) }
    }

    @Test fun repairsTruncatedFile() {
        val file = sample("A", 3)
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(String(bytes, Charsets.ISO_8859_1).indexOf("xref\n0")))
        PdfFile(file).use { assertEquals("A page 3", it.pageText(2)) }
    }

    @Test fun readsFileWithLeadingJunk() {
        val file = sample("A", 2)
        file.writeBytes("junk\r\n".toByteArray() + file.readBytes())
        PdfFile(file).use { assertEquals(2, it.pages.size) }
    }

    @Test fun passwordRoundTrip() {
        val locked = folder.newFile()
        val open = folder.newFile()
        PdfFile(sample("A", 3)).use { PdfOps.rewrite(it, locked, PdfEncryptor("pässword"), quiet) }

        fun refusal(password: String) = assertThrows(PdfLockedException::class.java) { PdfFile(locked, password) }.reason
        assertEquals(PdfLockedException.Reason.Needed, refusal(""))
        assertEquals(PdfLockedException.Reason.Wrong, refusal("nope"))
        PdfFile(locked, "pässword").use { pdf ->
            assertTrue(pdf.encrypted)
            assertEquals("A page 2", pdf.pageText(1))
            PdfOps.rewrite(pdf, open, null, quiet)
        }
        PdfFile(open).use { pdf ->
            assertFalse(pdf.encrypted)
            assertEquals(listOf("A page 1", "A page 2", "A page 3"), pdf.texts())
            assertEquals("Sample (one)\r", String(((pdf.resolve(pdf.trailer["Info"]) as PdfDict)["Title"] as PdfString).bytes))
        }
    }

    @Test fun rewriteReplacesOnlyChosenStreams() {
        val target = folder.newFile()
        PdfFile(sample("A", 2)).use { pdf ->
            val second = (pdf.pages[1].dict["Contents"] as PdfRef).number
            PdfOps.rewrite(pdf, target, null, quiet) {
                if (it.owner.number == second) Replacement(PdfDict(), "(new)".toByteArray()) else null
            }
        }
        PdfFile(target).use { assertEquals(listOf("A page 1", "new"), it.texts()) }
    }

    @Test fun photosBecomePages() {
        val jpeg = folder.newFile().apply { writeBytes(ByteArray(500) { it.toByte() }) }
        val target = folder.newFile()
        val photos = listOf(PhotoPage(jpeg, 4000, 3000, 3, 0), PhotoPage(jpeg, 4000, 3000, 1, 90))
        PdfOps.fromPhotos(2, target, PaperSize.A4, 24.0, quiet) { photos[it] }
        PdfFile(target).use { pdf ->
            val boxes = pdf.pages.map { page -> (page.dict["MediaBox"] as PdfArray).items.map { (it as PdfNumber).double } }
            assertTrue("landscape photo gets a landscape page", boxes[0][2] > boxes[0][3])
            assertTrue("turned photo gets a portrait page", boxes[1][2] < boxes[1][3])
            val resources = pdf.pages[1].dict["Resources"] as PdfDict
            val image = pdf.resolve((resources["XObject"] as PdfDict)["Photo"]) as PdfStream
            assertEquals(PdfName("DeviceGray"), image.dict["ColorSpace"])
            assertArrayEquals(jpeg.readBytes(), pdf.open(image).readBytes())
        }
    }

    @Test fun cancelStopsTheJob() {
        PdfFile(sample("A", 5)).use { pdf ->
            var seen = 0
            assertThrows(CancellationException::class.java) {
                PdfOps.select(pdf, pdf.pages.indices.map { PagePick(it) }, folder.newFile(), false) { done, _ ->
                    seen = done
                    if (done == 2) throw CancellationException()
                }
            }
            assertEquals(2, seen)
        }
    }

    @Test fun rejectsOtherFiles() {
        val file = folder.newFile().apply { writeText("hello") }
        val problem = assertThrows(ToolException::class.java) { PdfFile(file) }
        assertEquals("This file isn't a PDF.", problem.message)
        file.writeText("%PDF-1.4\nnothing here")
        assertThrows(PdfDamagedException::class.java) { PdfFile(file) }
    }

    @Test fun garbledInputNeverEscapesAsAnotherError() {
        val clean = sample("A", 3, field = "f").readBytes()
        val random = java.util.Random(7)
        val file = folder.newFile()
        repeat(400) {
            val bytes = clean.copyOf()
            repeat(1 + random.nextInt(30)) { bytes[9 + random.nextInt(bytes.size - 9)] = random.nextInt(256).toByte() }
            file.writeBytes(bytes)
            try {
                PdfFile(file).use { pdf -> PdfOps.rewrite(pdf, folder.root.resolve("out"), null, quiet) }
            } catch (_: ToolException) {
                // Expected for some of these.
            }
        }
    }

    @Test fun textFiltersDecode() {
        fun base85(text: String) = String(AsciiFilters.base85(text.toByteArray()))
        assertEquals("Man is", base85("9jqo^ Bl\na~>"))
        assertArrayEquals(ByteArray(4), AsciiFilters.base85("z~>".toByteArray()))
        assertEquals("Hi!", String(AsciiFilters.hex("48 69\n21>".toByteArray())))
        assertArrayEquals(byteArrayOf(0x70), AsciiFilters.hex("7>".toByteArray()))
        assertThrows(PdfDamagedException::class.java) { base85("9j{o") }
    }

    @Test fun lexerReadsAwkwardTokens() {
        fun parse(text: String) = PdfLexer(MemorySource(text.toByteArray(Charsets.ISO_8859_1))).parse()
        assertEquals("a(b)c\n\u0001", String((parse("(a(b)c\\n\\1)") as PdfString).bytes, Charsets.ISO_8859_1))
        assertArrayEquals(byteArrayOf(0x4A, 0x50), (parse("<4 A5>") as PdfString).bytes)
        assertEquals(PdfName("A B"), parse("/A#20B"))
        val dict = parse("<</A 1 0 R/B 1 0/C -.5>>") as PdfDict
        assertEquals(PdfRef(1), dict["A"])
        assertEquals(-0.5, (dict["C"] as PdfNumber).double, 0.0)
        assertNotNull(assertThrows(PdfDamagedException::class.java) { parse("[".repeat(5000)) })
    }
}
