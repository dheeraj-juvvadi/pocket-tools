package dev.dheeraj.pocket.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScannerRoundTripTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun workspace() = ScanStorage(context, UUID.randomUUID().toString())

    private fun placeDocument(): Pair<Bitmap, Crop> {
        val sheet = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        val ink = Paint()
        Canvas(sheet).apply {
            drawColor(Color.WHITE)
            ink.color = Color.RED
            drawRect(24f, 24f, 138f, 212f, ink)
            ink.color = Color.GREEN
            drawRect(182f, 24f, 296f, 212f, ink)
            ink.color = Color.BLUE
            drawRect(182f, 268f, 296f, 456f, ink)
            ink.color = Color.BLACK
            drawRect(24f, 268f, 138f, 456f, ink)
        }
        val desk = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
        val points = floatArrayOf(48f, 54f, 410f, 80f, 388f, 578f, 82f, 554f)
        val matrix = Matrix()
        check(matrix.setPolyToPoly(floatArrayOf(0f, 0f, 320f, 0f, 320f, 480f, 0f, 480f), 0, points, 0, 4))
        Canvas(desk).apply {
            drawColor(Color.rgb(34, 34, 34))
            drawBitmap(sheet, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        sheet.recycle()
        val corners = List(4) { Corner(points[2 * it] / desk.width, points[2 * it + 1] / desk.height) }
        return desk to Crop(corners)
    }

    private suspend fun importSynthetic(store: ScanStorage): ScanPage {
        val (image, crop) = placeDocument()
        val uri = store.cameraUri()
        requireNotNull(context.contentResolver.openOutputStream(uri)).use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
        return store.import(uri, InputSource.SystemCamera).copy(crop = crop)
    }

    @Test fun nativeCaptureFindsClearEdgesAndKeepsTheFullPageForReset() = runBlocking {
        val store = workspace()
        try {
            val (image, expected) = placeDocument()
            val out = ByteArrayOutputStream()
            check(image.compress(Bitmap.CompressFormat.JPEG, 94, out))
            image.recycle()
            val page = store.capture(out.toByteArray())
            expected.points.zip(page.crop.points).forEach { (target, found) ->
                assertEquals(target.x, found.x, .035f)
                assertEquals(target.y, found.y, .035f)
            }
            val reset = store.render(page.copy(crop = Crop.Full), 1024)
            assertEquals(480, reset.width)
            assertEquals(640, reset.height)
            reset.recycle()
            assertTrue(runCatching { store.capture(ByteArray(0)) }.isFailure)
        } finally {
            store.delete()
        }
    }

    @Test fun fullEditionReadsTextAndWritesASearchableScanLocally() = runBlocking {
        org.junit.Assume.assumeTrue(dev.dheeraj.pocket.BuildConfig.FLAVOR == "full")
        val store = workspace()
        val destination = workspace()
        try {
            val image = Bitmap.createBitmap(1152, 800, Bitmap.Config.ARGB_8888)
            Canvas(image).apply {
                drawColor(Color.WHITE)
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 64f }
                drawText("POCKET CAMERA", 64f, 140f, text)
                drawText("Field Studio", 64f, 310f, text)
                drawText("December 2026", 64f, 430f, text)
            }
            val uri = store.cameraUri()
            context.contentResolver.openOutputStream(uri)!!.use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            image.recycle()
            val page = store.import(uri, InputSource.SystemCamera).copy(crop = Crop.Full)
            assertTrue(store.read(page).contains("CAMERA", ignoreCase = true))
            val prepared = store.prepare(ScanBook(listOf(page)), PdfOptions("Proof.pdf", searchable = true)) {}
            assertEquals(0, prepared.pagesWithoutText)
            val export = destination.cameraUri()
            store.save(export, prepared)
            val bytes = context.contentResolver.openInputStream(export)!!.use { it.readBytes() }
            assertTrue(bytes.toString(Charsets.ISO_8859_1).contains("3 Tr"))
        } finally {
            store.delete()
            destination.delete()
        }
    }

    @Test fun perspectiveAndRotationRespectTheOriginalFourCorners() = runBlocking {
        val store = workspace()
        try {
            val page = importSynthetic(store)
            val full = store.render(page.copy(crop = Crop.Full), 1024)
            val detected = full.findDocument()
            full.recycle()
            assertNotNull(detected)
            requireNotNull(detected).points.zip(page.crop.points).forEach { (found, expected) ->
                assertEquals(expected.x, found.x, .03f)
                assertEquals(expected.y, found.y, .03f)
            }
            val flat = store.render(page, 1024)
            assertTrue(flat.height > flat.width)
            assertEquals(Color.RED, flat.getPixel(flat.width / 4, flat.height / 4))
            assertEquals(Color.GREEN, flat.getPixel(3 * flat.width / 4, flat.height / 4))
            assertEquals(Color.BLUE, flat.getPixel(3 * flat.width / 4, 3 * flat.height / 4))
            assertEquals(Color.BLACK, flat.getPixel(flat.width / 4, 3 * flat.height / 4))
            val rotated = store.render(page.rotate(), 1024)
            assertEquals(flat.width, rotated.height)
            assertEquals(flat.height, rotated.width)
            assertEquals(Color.BLACK, rotated.getPixel(rotated.width / 4, rotated.height / 4))
            assertEquals(Color.RED, rotated.getPixel(3 * rotated.width / 4, rotated.height / 4))
            rotated.recycle()
            flat.recycle()
        } finally {
            store.delete()
        }
    }

    @Test fun threeEditedPagesSaveAndRenderFromAContentUri() = runBlocking {
        val store = workspace()
        val destination = workspace()
        try {
            val page = importSynthetic(store)
            val book = ScanBook(listOf(
                page, page.rotate().copy(key = "rotated"), page.copy(key = "mono", finish = Finish.Ink)
            ))
            val observed = mutableListOf<Int>()
            val exported = store.prepare(book, PdfOptions("Three pages.pdf", PaperSize.A4)) { observed.add(it) }
            assertEquals(listOf(1, 2, 3), observed)
            assertEquals(3, exported.pages)
            assertTrue(exported.bytes > 1000)
            // The test owns both keys, so no user document picker or public file is needed.
            val uri = destination.cameraUri()
            val result = store.save(uri, exported)
            assertEquals(exported.bytes, result.bytes)
            val descriptor = requireNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
            PdfRenderer(descriptor).use { pdf ->
                assertEquals(3, pdf.pageCount)
                for (index in 0..2) pdf.openPage(index).use { p ->
                    assertEquals(if (index == 1) 842 else 595, p.width)
                    assertEquals(if (index == 1) 595 else 842, p.height)
                    val surface = Bitmap.createBitmap(p.width, p.height, Bitmap.Config.ARGB_8888)
                    p.render(surface, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val pixel = surface.getPixel(p.width / 4, p.height / 4)
                    val diagnostic = "Page ${index + 1}, expected quadrant colour, got ${pixel.toUInt().toString(16)}"
                    if (index == 0) {
                        assertTrue(diagnostic, Color.red(pixel) > 225 && Color.green(pixel) < 40)
                    } else {
                        assertTrue(diagnostic, Color.red(pixel) < 40 && Color.green(pixel) < 40)
                    }
                    surface.recycle()
                }
            }
        } finally {
            store.delete()
            destination.delete()
        }
    }

    @Test fun searchableLayerPreservesUnicodeAndNeverPaintsOverTheImage() {
        val output = File.createTempFile("scan-text", ".pdf", context.cacheDir)
        try {
            val image = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            output.outputStream().buffered().use { out ->
                val writer = ScanPdf(out, PaperSize.Auto)
                writer.addPage(400, 600, listOf(TextLine("Invoice ₹ 107", 10, 10, 190, 32))) { stream ->
                    check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream))
                }
                writer.finish()
            }
            image.recycle()
            PdfRenderer(ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                pdf.openPage(0).use { page ->
                    if (Build.VERSION.SDK_INT >= 35) {
                        assertTrue(page.searchText("Invoice").isNotEmpty())
                        assertTrue(page.textContents.joinToString(" ") { it.text }.contains("₹"))
                    }
                    val rendered = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    for (y in 4 until 52) for (x in 2 until 285) {
                        assertTrue(Color.red(rendered.getPixel(x, y)) >= 250)
                    }
                    rendered.recycle()
                }
            }
        } finally {
            output.delete()
        }
    }
}
