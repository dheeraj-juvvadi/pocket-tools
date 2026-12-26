package dev.dheeraj.pocket.fit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.extras.ExtraShareProvider
import dev.dheeraj.pocket.photo.Dimensions
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FitEngineAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "scan-camera/fit-test-" + System.nanoTime()).apply { mkdirs() }
    private fun uri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)

    @After fun cleanup() { folder.deleteRecursively() }

    private fun noise(): File {
        val bitmap = Bitmap.createBitmap(960, 640, Bitmap.Config.ARGB_8888)
        val random = Random(99)
        val pixels = IntArray(960 * 640) { random.nextInt() or -0x1000000 }
        bitmap.setPixels(pixels, 0, 960, 0, 0, 960, 640)
        val file = File(folder, "source.jpg")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bitmap.recycle()
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_MAKE, "Device manufacturer")
            setAttribute(ExifInterface.TAG_ARTIST, "Private name")
            setLatLong(12.99, 80.14)
            saveAttributes()
        }
        return file
    }

    @Test fun strictLimitRotationPrivacyAndSavedByteIdentity() = runBlocking {
        val source = noise()
        val original = source.readBytes()
        val loaded = FitEngine.open(app.contentResolver, uri(source))
        assertEquals(Dimensions(640, 960), loaded.photo.size)
        assertEquals(source.length(), loaded.originalBytes)
        val output = FitEngine.prepare(app.contentResolver, loaded, FitSpec(50))
        val destination = File(folder, "submission.jpg")
        FitEngine.save(app.contentResolver, loaded, output, uri(destination))
        assertArrayEquals(output.checkedBytes(), destination.readBytes())
        assertTrue(destination.length() in 1L..49_999L)
        assertTrue(abs(output.encoded.size.ratio - loaded.photo.size.ratio) < .005f)
        val clean = ExifInterface(destination)
        assertNull(clean.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(clean.getAttribute(ExifInterface.TAG_ARTIST))
        assertNull(clean.latLong)
        assertTrue(runCatching { FitEngine.save(app.contentResolver, loaded, output, uri(source)) }
            .exceptionOrNull() is FitLimit)
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun fixedPixelsStayFixedOrReportFailure() = runBlocking {
        val source = FitEngine.open(app.contentResolver, uri(noise()))
        val required = Dimensions(230, 300)
        val output = FitEngine.prepare(app.contentResolver, source, FitSpec(20, required, Framing.Crop))
        val result = BitmapFactory.decodeByteArray(output.checkedBytes(), 0, output.encoded.data.size)
        assertEquals(required, Dimensions(result.width, result.height))
        assertTrue(output.encoded.data.size < 20_000)
        val invalid = runCatching { FitEngine.prepare(app.contentResolver, source, FitSpec(1, required)) }
        assertTrue(invalid.exceptionOrNull() is FitLimit)
    }

    @Test fun whiteMarginsAndMovableCropUseDifferentRealPixels() = runBlocking {
        val source = File(folder, "zones.png")
        val picture = Bitmap.createBitmap(900, 300, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        canvas.drawColor(Color.RED)
        canvas.drawRect(600f, 0f, 900f, 300f, Paint().apply { color = Color.BLUE })
        source.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        picture.recycle()
        val input = FitEngine.open(app.contentResolver, uri(source))
        val target = Dimensions(200, 200)
        val fit = FitEngine.prepare(app.contentResolver, input, FitSpec(20, target))
        val edge = fit.preview.getPixel(100, 10)
        assertTrue(Color.red(edge) > 245 && Color.green(edge) > 245 && Color.blue(edge) > 245)
        val crop = FitEngine.prepare(app.contentResolver, input, FitSpec(20, target, Framing.Crop, x = 1f))
        assertTrue(Color.blue(crop.preview.getPixel(100, 10)) > 245)
        val share = FitEngine.share(app, crop)
        try {
            assertEquals("image/jpeg", app.contentResolver.getType(share))
            val read = app.contentResolver.openInputStream(share)!!.use { it.readBytes() }
            assertArrayEquals(crop.checkedBytes(), read)
        } finally {
            val sharedFolder = share.pathSegments.first()
            if (sharedFolder.startsWith("fit-")) File(ExtraShareProvider.outputRoot(app), sharedFolder).deleteRecursively()
        }
    }
}
