package dev.dheeraj.pocket.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoFilesAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = app.contentResolver
    private val folder = File(app.cacheDir, "scan-camera/photo-test-" + System.nanoTime()).apply { mkdirs() }
    private fun file(name: String) = File(folder, name)
    private fun uri(name: String) = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file(name))

    @After fun clearTempFiles() {
        folder.deleteRecursively()
    }

    private fun photo(w: Int, h: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG) {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { i, colour ->
            paint.color = colour
            val x = (i % 2) * w / 2f
            val y = (i / 2) * h / 2f
            canvas.drawRect(x, y, x + w / 2f, y + h / 2f, paint)
        }
        file("source").outputStream().use { assertTrue(bitmap.compress(format, 99, it)) }
        bitmap.recycle()
    }

    @Test fun exifOrientationAndMirrorsMatchPhysicalCornerLocations() = runBlocking {
        photo(128, 80, Bitmap.CompressFormat.JPEG)
        val expected = listOf(Color.RED, Color.GREEN, Color.YELLOW, Color.BLUE,
            Color.RED, Color.BLUE, Color.YELLOW, Color.GREEN)
        for (orientation in 1..8) {
            ExifInterface(file("source")).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
            val source = PhotoFiles.open(resolver, uri("source"))
            assertEquals(if (orientation < 5) Dimensions(128, 80) else Dimensions(80, 128), source.size)
            val corner = source.preview.getPixel(10, 10)
            val reference = expected[orientation - 1]
            for (shift in listOf(0, 8, 16)) {
                assertTrue("orientation $orientation", abs((corner ushr shift and 255) -
                    (reference ushr shift and 255)) <= 8)
            }
        }
    }

    @Test fun fullResolutionRotatedExportUsesTheOriginalAcrossTiles() = runBlocking {
        photo(3072, 2048)
        val started = SystemClock.elapsedRealtime()
        val source = PhotoFiles.open(resolver, uri("source"))
        val loaded = SystemClock.elapsedRealtime()
        assertEquals(Dimensions(3072, 2048), source.size)
        assertTrue(source.preview.width < source.size.w)
        assertTrue(source.preview.width.toLong() * source.preview.height <= 1_925_000)
        assertTrue(source.draft.width <= 720)
        val progress = mutableListOf<Float>()
        val destination = uri("rotated.png")
        val graded = PhotoRecipe(grade = Grade().withLook(Look.Coast))
        val quick = PhotoFiles.preview(source, graded, true)
        val draftReady = SystemClock.elapsedRealtime()
        val fine = PhotoFiles.preview(source, graded, false)
        val fullReady = SystemClock.elapsedRealtime()
        assertTrue(quick.image.width < fine.image.width)
        assertTrue(quick.histogram.luma.sum() > 0 && fine.histogram.luma.sum() > 0)
        val output = PhotoFiles.export(resolver, folder, source, PhotoRecipe(frame = Frame(turns = 1)),
            ExportOptions(format = PhotoFormat.Png), destination) { progress.add(it) }
        val exported = SystemClock.elapsedRealtime()
        Log.i("PocketPhotoTest", "6 MP 3072×2048 · open ${loaded - started} ms · " +
            "look draft ${draftReady - loaded} ms · preview ${fullReady - draftReady} ms · " +
            "rotate + PNG export ${exported - fullReady} ms")
        assertTrue(output.bytes > 0)
        assertEquals(1f, progress.last(), .0001f)
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(Dimensions(2048, 3072), output.size)
        val image = BitmapFactory.decodeFile(file("rotated.png").path)
        try {
            assertEquals(output.size, Dimensions(image.width, image.height))
            assertEquals(Color.BLUE, image.getPixel(0, 0))
            assertEquals(Color.BLUE, image.getPixel(1023, 1024))
            assertEquals(Color.RED, image.getPixel(1024, 1024))
            assertEquals(Color.YELLOW, image.getPixel(1023, 2048))
            assertEquals(Color.GREEN, image.getPixel(2047, 3071))
        } finally {
            image.recycle()
        }
    }

    @Test fun cropGradeResizePreviewAndSaveRoundTrip() = runBlocking {
        photo(1200, 800)
        val source = PhotoFiles.open(resolver, uri("source"))
        val recipe = PhotoRecipe(grade = Grade().set(Adjustment.Saturation, -100),
            frame = Frame(angle = -65).cropTo(Aspect.Square, source.size))
        val preview = PhotoFiles.preview(source, recipe, false)
        val before = preview.before.getPixel(45, 45)
        assertTrue(Color.red(before) > Color.green(before))
        val after = preview.image.getPixel(45, 45)
        assertEquals(Color.red(after), Color.green(after))
        val output = PhotoFiles.export(resolver, folder, source, recipe,
            ExportOptions(quality = 92, longest = 480), uri("copy.jpg")) {}
        assertEquals(Dimensions(480, 480), output.size)
        val loaded = PhotoFiles.open(resolver, output.uri)
        val pixel = loaded.preview.getPixel(40, 40)
        assertTrue(abs(Color.red(after) - Color.red(pixel)) < 5)
        val unchanged = PhotoFiles.open(resolver, uri("source")).preview.getPixel(45, 45)
        assertEquals(Color.RED, unchanged)
        assertTrue(folder.listFiles().orEmpty().none { it.extension == "part" })
    }

    @Test fun missingOrDamagedPreparedPhotosNeverOverwriteADestination() = runBlocking {
        photo(120, 90)
        val source = PhotoFiles.open(resolver, uri("source"))
        val original = file("source").readBytes()
        val existing = byteArrayOf(1, 4, 8, 12)
        file("previous").writeBytes(existing)
        val ready = PhotoFiles.prepare(resolver, folder, source, PhotoRecipe(), ExportOptions(kb = 3)) {}
        assertTrue(ready.bytes in 1..2_999)
        assertTrue(runCatching { ready.deliver(resolver, folder, source.uri) }.isFailure)
        assertTrue(file("source").readBytes().contentEquals(original))
        ready.file(folder).writeBytes(byteArrayOf(1))
        assertTrue(runCatching { ready.deliver(resolver, folder, uri("previous")) }.isFailure)
        ready.release(folder)
        assertTrue(runCatching { ready.deliver(resolver, folder, uri("previous")) }.isFailure)
        assertTrue(file("previous").readBytes().contentEquals(existing))
    }

    @Test fun sameUriIsRefusedBeforeWriting() = runBlocking {
        photo(320, 240)
        val source = PhotoFiles.open(resolver, uri("source"))
        val result = runCatching {
            PhotoFiles.export(resolver, folder, source, PhotoRecipe(), ExportOptions(), source.uri) {}
        }
        assertTrue(result.isFailure)
        assertEquals(source.size, PhotoFiles.open(resolver, source.uri).size)
    }
}
