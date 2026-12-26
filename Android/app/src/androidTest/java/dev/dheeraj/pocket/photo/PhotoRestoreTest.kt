package dev.dheeraj.pocket.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.FreshPicker
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoRestoreTest {
    @get:Rule val compose = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "scan-camera/edit-" + System.nanoTime()).apply { mkdirs() }
    private val original = File(folder, "photo.png")
    private val pending = File(app.cacheDir, "photo-export")
    private val prior = pending.listFiles().orEmpty().toSet()
    private val deliveries = AtomicInteger()
    private val state = StateRestorationTester(compose)
    private fun staged() = pending.listFiles().orEmpty().toSet() - prior
    private fun uri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)

    @After fun cleanup() {
        folder.deleteRecursively()
        staged().forEach { it.delete() }
    }

    private fun await(label: String) {
        compose.waitUntil(15_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun choose(label: String) {
        compose.onNodeWithText(label).performScrollTo().performClick()
    }

    private fun export() {
        compose.onNode(hasText("Export") or hasContentDescription("Export photo")).performClick()
        await("Export a copy")
    }

    private fun edit(destination: File?, noise: Boolean = false): FreshPicker {
        val image = Bitmap.createBitmap(900, 600, Bitmap.Config.ARGB_8888)
        if (noise) {
            val random = Random(23)
            val pixels = IntArray(900 * 600) { random.nextInt() or Color.BLACK }
            image.setPixels(pixels, 0, 900, 0, 0, 900, 600)
        } else image.eraseColor(Color.rgb(230, 104, 61))
        original.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        val target = destination?.let(::uri)
        val picker = FreshPicker(target)
        val input = uri(original)
        state.setContent {
            picker.Host {
                PocketTheme(dark = !noise) {
                    PhotoScreen(onBack = {}, onSaved = { saved, name ->
                        if (saved == target && name.isNotBlank()) deliveries.incrementAndGet()
                    }, initialUri = input)
                }
            }
        }
        await("Light")
        compose.onNodeWithContentDescription("Increase Exposure").performClick()
        choose("Crop")
        compose.onNodeWithContentDescription("Rotate 90 degrees clockwise").performClick()
        choose("1:1")
        await("600 × 600")
        return picker
    }

    private fun openFiles(picker: FreshPicker): File {
        choose("Save copy")
        compose.waitUntil(15_000) { picker.launched }
        return staged().single()
    }

    @Test fun finishedCropAndLookSurviveThePickerEvenIfTheSourceDisappears() {
        val destination = File(folder, "edited.png")
        val picker = edit(destination)
        choose("Looks")
        choose("Silver")
        export()
        choose("PNG")
        val prepared = openFiles(picker)
        val expected = prepared.readBytes()
        assertTrue(original.delete())
        state.emulateSavedInstanceStateRestore()
        compose.waitUntil(15_000) { deliveries.get() == 1 && !prepared.exists() }
        await("Copy saved")
        assertTrue(picker.restored)
        assertEquals(1, deliveries.get())
        assertArrayEquals(expected, destination.readBytes())
        val result = BitmapFactory.decodeFile(destination.path)
        assertEquals(Dimensions(600, 600), Dimensions(result.width, result.height))
        val pixel = result.getPixel(100, 300)
        assertTrue(abs(Color.red(pixel) - Color.green(pixel)) <= 1)
        assertTrue(abs(Color.green(pixel) - Color.blue(pixel)) <= 1)
        result.recycle()
    }

    @Test fun cancelledPickerKeepsCropOptionsUndoRedoAndExposure() {
        val picker = edit(null)
        val untouched = original.readBytes()
        export()
        choose("PNG")
        val prepared = openFiles(picker)
        state.emulateSavedInstanceStateRestore()
        await("600 × 600")
        compose.waitUntil(10_000) { !prepared.exists() }
        assertTrue(picker.restored)
        assertEquals(0, deliveries.get())
        compose.onNodeWithContentDescription("Undo").performClick()
        await("600 × 900")
        compose.onNodeWithContentDescription("Redo").performClick()
        await("600 × 600")
        choose("Light")
        await("+0.05 EV")
        export()
        compose.onNodeWithText("PNG").assertIsSelected()
        assertArrayEquals(untouched, original.readBytes())
    }

    @Test fun customMegabytesFitTheEditedPhotoAndReturnTheExactCheckedJpeg() {
        val destination = File(folder, "edited.jpg")
        val picker = edit(destination, noise = true)
        val untouched = original.readBytes()
        export()
        choose("Fit to file size")
        compose.onNode(hasText("MB") and hasClickAction()).performScrollTo().performClick()
        val field = compose.onNodeWithContentDescription("File limit")
        field.performTextReplacement("0.0001")
        compose.onNodeWithText("Save copy").assertIsNotEnabled()
        field.performTextReplacement("0.037")
        await("Under 0.037 MB")
        compose.onNodeWithText("Save copy").assertIsEnabled()
        val prepared = openFiles(picker)
        val expected = prepared.readBytes()
        assertTrue(expected.size in 1..36_999)
        state.emulateSavedInstanceStateRestore()
        compose.waitUntil(15_000) { deliveries.get() == 1 && !prepared.exists() }
        await(dev.dheeraj.pocket.fit.exactBytes(expected.size.toLong()))
        assertArrayEquals(expected, destination.readBytes())
        assertArrayEquals(untouched, original.readBytes())
        val result = BitmapFactory.decodeFile(destination.path)
        assertEquals(result.width, result.height)
        assertTrue(result.width in 100 until 600)
        result.recycle()
        assertFalse(prepared.exists())
    }
}
