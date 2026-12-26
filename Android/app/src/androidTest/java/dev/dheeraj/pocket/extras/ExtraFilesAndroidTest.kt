package dev.dheeraj.pocket.extras

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.util.Random
import kotlin.math.abs

/** Runs the file engines against Android's own PDF renderer, codecs and content resolver. */
@RunWith(AndroidJUnit4::class)
class ExtraFilesAndroidTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val quiet = Steps { _, _ -> }
    private lateinit var folder: File

    @Before fun prepare() {
        folder = File(ExtraShareProvider.outputRoot(context), "device-test").apply { deleteRecursively(); mkdirs() }
    }

    @After fun clear() { folder.deleteRecursively() }

    @Test fun exactCopiesRespectWholeImageAndCropSettings() {
        val source = File(folder, "wide.png")
        val image = Bitmap.createBitmap(800, 200, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        android.graphics.Canvas(image).drawRect(0f, 0f, 150f, 200f, android.graphics.Paint().apply { color = Color.RED })
        source.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        for (crop in listOf(false, true)) {
            val target = File(folder, "shape-$crop.jpg")
            val plan = PhotoOptions(SizeRule.Under(20_000), Resize.Exact(300, 400, crop), PhotoFormat.Jpeg, false)
            PhotoEngine.process(source, plan, target, 2_000_000L) {}
            val decoded = android.graphics.BitmapFactory.decodeFile(target.path)
            assertEquals(300, decoded.width)
            assertEquals(400, decoded.height)
            assertTrue(target.length() in 1 until 20_000L)
            assertTrue(Color.blue(decoded.getPixel(158, 211)) > 245)
            val corner = decoded.getPixel(18, 10)
            if (crop) {
                assertTrue(Color.red(corner) < 20)
                assertTrue(Color.blue(decoded.getPixel(22, 196)) > 235)
            } else {
                assertTrue(Color.red(corner) > 240 && Color.green(corner) > 240)
                assertTrue(Color.red(decoded.getPixel(22, 196)) > 235)
            }
            decoded.recycle()
        }
    }

    @Test fun redactionIsAnOpaqueLosslessBitmapWithoutSourceMetadata() {
        val source = File(folder,"source.png")
        val target = File(folder,"covered.png")
        val image = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.MAGENTA)
        source.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.appendBytes("private data".toByteArray())
        val output = ScreenshotCopies.redact(source,
            listOf(Cover(Region(.123f, .156f, .369f, .456f)), Cover(Region(.5f, 0f, 1f, .5f), true)),
            target) {}
        assertEquals("image/png", output.mime)
        assertTrue(!output.file.readBytes().toString(Charsets.ISO_8859_1).contains("private data"))
        val decoded = android.graphics.BitmapFactory.decodeFile(output.file.path)
        assertEquals(400, decoded.width)
        for (row in 31 until 92) for (col in 49 until 148) assertEquals(Color.BLACK, decoded.getPixel(col, row))
        assertEquals(Color.WHITE, decoded.getPixel(300, 20))
        assertEquals(Color.MAGENTA, decoded.getPixel(24, 24))
        assertEquals(Color.MAGENTA, image.getPixel(122, 83))
    }

    @Test fun overlapsAreFoundInRealPngFilesAndTheJoinIsPixelExact() {
        val w = 240
        val h = 1460
        val original = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val random = Random(38)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (i in row.indices) row[i] = Color.rgb(random.nextInt(255), random.nextInt(255), random.nextInt(255))
            original.setPixels(row, 0, w, 0, y, w, 1)
        }
        val files = listOf(0, 505, 780).map { y ->
            val f = File(folder, "piece" + y + ".png")
            val piece = Bitmap.createBitmap(original, 0, y, w, 680)
            f.outputStream().use { assertTrue(piece.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            PhotoSource(ImportedFile(f, f.name), android.util.Size(w, 680), emptyList())
        }
        val joined = ScreenshotJoin.open(files) {}
        assertEquals(h, joined.initial.height)
        assertEquals(listOf(175,405), joined.initial.seams.map { it.total })
        val saved = ScreenshotJoin.save(joined.images, joined.initial, File(folder, "conversation.png")) {}
        val proof = android.graphics.BitmapFactory.decodeFile(saved.file.path)
        assertTrue(original.sameAs(proof))
    }

    @Test fun renderedSignatureIsWhereAFingerPutItOnEveryPageRotation() {
        val source = colours("sheet.pdf", Color.WHITE, Color.GREEN)
        val line = Handwriting(listOf(listOf(InkPoint(.05f, .5f), InkPoint(.95f, .5f))), 3f)
        val mark = InkMark(line, Region(.20f, .58f, .66f, .78f), InkColour.Black, .055f)
        for (turn in 0..270 step 90) {
            val rotated = File(folder, "turn" + turn + ".pdf")
            PdfFile(source).use { PdfOps.select(it,listOf(PagePick(0,turn), PagePick(1)), rotated,true,quiet) }
            val target = File(folder, "test" + turn + ".pdf")
            PdfFile(rotated).use { PdfOps.sign(it, 0, mark, target, quiet) }
            val rendered = drawn(target,0)
            val x = (rendered.width * mark.box.midX).toInt()
            val y = (rendered.height * mark.box.midY).toInt()
            assertTrue("Mark on rotated page " + turn, Color.red(rendered.getPixel(x,y)) < 80)
            assertEquals(Color.WHITE, rendered.middle())
            assertEquals(Color.GREEN, drawn(target,1).middle())
        }
    }

    @Test fun mergedAndTurnedPagesDraw() {
        val merged = File(folder, "merged.pdf")
        PdfFile(colours("a.pdf", Color.RED, Color.GREEN)).use { a ->
            PdfFile(colours("b.pdf", Color.BLUE)).use { b -> PdfOps.merge(listOf(b to "b", a to "a"), merged, quiet) }
        }
        assertEquals(listOf(Color.BLUE, Color.RED, Color.GREEN), (0..2).map { drawn(merged, it).middle() })

        val picked = File(folder, "picked.pdf")
        PdfFile(merged).use { PdfOps.select(it, listOf(PagePick(2, 90), PagePick(0)), picked, keepOutline = true, quiet) }
        val turned = drawn(picked, 0)
        assertEquals(Color.GREEN, turned.middle())
        assertTrue("A turned portrait page is landscape", turned.width > turned.height)
        assertEquals(Color.BLUE, drawn(picked, 1).middle())
    }

    @Test fun compressedPdfIsSmallerAndLooksTheSame() {
        val page = File(folder, "page.jpg")
        val original = File(folder, "photo.pdf")
        PdfOps.fromPhotos(1, original, PaperSize.A4, 0.0, quiet) {
            PhotoEngine.page(photo("photo.jpg"), page, compact = false, budget = BUDGET)
        }
        val small = File(folder, "small.pdf")
        PdfFile(original).use { PdfShrinker(it, PdfLevel.Small).write(small, quiet) }
        assertTrue("${small.length()} of ${original.length()}", small.length() < original.length() / 2)
        assertClose(drawn(original, 0).middle(), drawn(small, 0).middle())
    }

    @Test fun pagesExportAtTheChosenResolution() {
        val source = colours("a.pdf", Color.RED)
        PagePreviews.open(source).use { renderer ->
            for (format in listOf(PhotoFormat.Jpeg, PhotoFormat.Png)) {
                val target = File(folder, "page.${format.name}")
                val made = PdfImages.export(renderer, 0, 144, format, BUDGET, target)
                assertEquals(600 to 800, made.width to made.height)
                assertEquals(format, PhotoEngine.formatOf(target))
                assertClose(Color.RED, PhotoEngine.preview(target, 200)!!.middle())
            }
            assertTrue(PdfImages.export(renderer, 0, 600, PhotoFormat.Jpeg, 100_000, File(folder, "capped.jpg")).reduced)
        }
    }

    @Test fun passwordIsNeededAndWorks() {
        val locked = File(folder, "locked.pdf")
        PdfFile(colours("a.pdf", Color.RED)).use { PdfOps.rewrite(it, locked, PdfEncryptor("Orchid-42"), quiet) }
        assertEquals(PdfLockedException.Reason.Needed, assertThrows(PdfLockedException::class.java) { PdfFile(locked) }.reason)
        assertEquals(PdfLockedException.Reason.Wrong, assertThrows(PdfLockedException::class.java) { PdfFile(locked, "orchid") }.reason)
        PdfFile(locked, "Orchid-42").use { assertEquals(1, it.pages.size) }
    }

    @Test fun photoFitsTheLimitUprightWithoutDetails() {
        val source = photo("photo.jpg") {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_MODEL, "Test camera")
            setLatLong(12.5, 77.5)
        }
        assertEquals(setOf("Location", "Camera"), PhotoEngine.details(source).map { it.label }.toSet())
        for (format in PhotoFormat.entries) {
            val target = File(folder, "out.${format.name}")
            val options = PhotoOptions(SizeRule.Under(120_000), Resize.LongEdge(1000), format, keepDetails = false)
            val made = PhotoEngine.process(source, options, target, BUDGET) {}
            assertTrue("$format ${target.length()}", target.length() in 1 until 120_000)
            assertTrue("$format stays upright", made.height > made.width)
            assertEquals(format, PhotoEngine.formatOf(target))
            assertTrue(PhotoEngine.details(target).isEmpty())
        }
    }

    @Test fun exactCeilingIsCheckedAfterCameraDetailsAreAdded() {
        val source = photo("original.jpg") {
            setAttribute(ExifInterface.TAG_MODEL, "Pocket optics")
            setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "A".repeat(14_000))
        }
        val before = source.readBytes()
        val strict = File(folder, "strict.jpg")
        val resized = File(folder, "metadata.jpg")
        val keep = PhotoOptions(SizeRule.Under(source.length()), Resize.Original, PhotoFormat.Jpeg, keepDetails = true)
        val first = PhotoEngine.process(source, keep, strict, BUDGET) {}
        assertTrue(first.bytes in 1 until source.length())
        val cap = 73_000L
        val smaller = PhotoEngine.process(source, keep.copy(rule = SizeRule.Under(cap)), resized, BUDGET) {}
        assertEquals(smaller.bytes, resized.length())
        assertTrue(resized.length() in 1 until cap)
        assertEquals("Pocket optics", ExifInterface(resized).getAttribute(ExifInterface.TAG_MODEL))
        assertEquals(14_000, ExifInterface(resized).getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)!!.length)
        assertThrows(ToolException::class.java) {
            PhotoEngine.process(source, keep.copy(rule = SizeRule.Under(9_000)), File(folder, "too-small.jpg"), BUDGET) {}
        }
        assertArrayEquals(before, source.readBytes())
    }

    @Test fun cleaningKeepsPixelsAndDirection() {
        val source = photo("photo.jpg") {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setLatLong(12.5, 77.5)
        }
        val target = File(folder, "clean.jpg")
        PhotoEngine.clean(source, target, BUDGET)
        assertTrue(PhotoEngine.details(target).isEmpty())
        assertTrue(PhotoEngine.preview(source, 300)!!.sameAs(PhotoEngine.preview(target, 300)!!))
    }

    @Test fun sharedFilesAreReadOnlyAndStayInTheirFolder() {
        val file = File(folder, "Two words.pdf").apply { writeText("shared") }
        val resolver = context.contentResolver
        val uri = ExtraShareProvider.uriFor(context, file)
        assertNotNull("The app manifest must declare ExtraShareProvider", uri)
        assertArrayEquals(file.readBytes(), resolver.openInputStream(uri!!)!!.use { it.readBytes() })
        assertEquals("application/pdf", resolver.getType(uri))
        resolver.query(uri, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals("Two words.pdf", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(6L, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        assertThrows(SecurityException::class.java) { resolver.openOutputStream(uri, "w") }

        val outside = File(context.cacheDir, "outside.pdf").apply { writeText("private") }
        val escape = Uri.parse("content://${uri.authority}/device-test/%2E%2E%2F%2E%2E%2F%2E%2E%2Foutside.pdf")
        assertThrows(FileNotFoundException::class.java) { resolver.openInputStream(escape) }
        outside.delete()
    }

    /** One flat 300 by 400 point page per colour. */
    private fun colours(name: String, vararg colours: Int) = File(folder, name).apply {
        val document = PdfDocument()
        colours.forEachIndexed { index, colour ->
            val page = document.startPage(PdfDocument.PageInfo.Builder(300, 400, index + 1).create())
            page.canvas.drawColor(colour)
            document.finishPage(page)
        }
        outputStream().use(document::writeTo)
        document.close()
    }

    /** A 2400 by 1600 photo with enough grain that its size depends on quality. */
    private fun photo(name: String, details: (ExifInterface.() -> Unit)? = null) = File(folder, name).apply {
        val random = Random(7)
        val pixels = IntArray(2400 * 1600) { i ->
            val grain = random.nextInt(24)
            Color.rgb(80 + i % 2400 / 24 + grain, 90 + grain, 60 + i / 2400 / 16 + grain)
        }
        val bitmap = Bitmap.createBitmap(pixels, 2400, 1600, Bitmap.Config.ARGB_8888)
        outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        if (details != null) ExifInterface(this).apply(details).saveAttributes()
    }

    private fun drawn(file: File, page: Int): Bitmap = runBlocking {
        PagePreviews(file).use { requireNotNull(it.page(page, 240)) { "Android couldn't draw page $page" } }
    }

    private fun Bitmap.middle() = getPixel(width / 2, height / 2)

    private fun assertClose(expected: Int, actual: Int) {
        val gap = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).maxOf { abs(it(expected) - it(actual)) }
        assertTrue("Colour moved by $gap", gap <= 24)
    }

    private companion object {
        const val BUDGET = 12_000_000L
    }
}
