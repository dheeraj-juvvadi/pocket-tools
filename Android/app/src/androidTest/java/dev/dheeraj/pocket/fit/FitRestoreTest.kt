package dev.dheeraj.pocket.fit

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.FreshPicker
import dev.dheeraj.pocket.extras.ExtraScreen
import dev.dheeraj.pocket.extras.ExtraShareProvider
import dev.dheeraj.pocket.extras.ExtraTools
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FitRestoreTest {
    @get:Rule val compose = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = "Restart-" + System.nanoTime()
    private val folder = File(app.cacheDir, "scan-camera/$id").apply { mkdirs() }
    private val target = File(folder, "submission.jpg")
    private val delivered = AtomicInteger()
    private fun uri(file: File): Uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
    private fun source(index: Int = 1): File {
        val file = File(folder, "$id-$index.png")
        val bitmap = Bitmap.createBitmap(700, 520, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(if (index == 1) Color.RED else Color.BLUE)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return file
    }
    private fun awaitText(label: String) {
        compose.waitUntil(12_000L) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun launch(label: String, picker: FreshPicker) {
        awaitText(label)
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(5_000L) { picker.launched }
    }
    private fun onSaved(saved: Uri, name: String) {
        if (saved == uri(target) && name.isNotBlank()) delivered.incrementAndGet()
    }
    @After fun cleanup() { folder.deleteRecursively() }

    @Test fun eachWriteIsReportedOnceEvenWhenTheDestinationIsReused() {
        val destination = uri(target)
        val first = SavedFit(destination, target.name)
        val second = SavedFit(destination, target.name)
        first.report { result, name ->
            onSaved(result, name)
            first.report(::onSaved)
        }
        first.report(::onSaved)
        assertEquals(1, delivered.get())
        second.report(::onSaved)
        second.report(::onSaved)
        assertEquals(2, delivered.get())
    }

    @Test fun savesThePreviewEvenIfTheOriginalDisappears() {
        val picker = FreshPicker(uri(target))
        val savedState = StateRestorationTester(compose)
        val original = source()
        val uri = uri(original)
        val pending = File(app.cacheDir, "extras/pending")
        val before = pending.listFiles().orEmpty().toSet()
        val visible = mutableStateOf(true)
        savedState.setContent {
            picker.Host { PocketTheme(dark = false) { if (visible.value) FitScreen(uri, {}, ::onSaved) } }
        }
        awaitText("Under 100 KB")
        compose.onNodeWithText("50 KB").performScrollTo().performClick()
        awaitText("Under 50 KB")
        launch("Save copy", picker)
        val staged = (pending.listFiles().orEmpty().toSet() - before).single()
        val expected = staged.readBytes()
        assertTrue(expected.size in 1..49_999)
        assertTrue(original.delete())
        savedState.emulateSavedInstanceStateRestore()
        compose.waitUntil(10_000L) { delivered.get() > 0 && !staged.exists() }
        assertTrue(picker.restored)
        assertEquals(1, delivered.get())
        // Leave the composition while the save snackbar is still visible,
        // then return with the same ViewModel, as on a configuration change.
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        compose.waitForIdle()
        assertEquals(1, delivered.get())
        assertArrayEquals(expected, target.readBytes())
    }

    @Test fun finishedCopySurvivesTheFilePickerWithANewViewModel() = restoreSet(false)

    @Test fun cancellingAFolderPickerRestoresEveryPreparedCopy() = restoreSet(true)

    private fun restoreSet(many: Boolean) {
        val picker = FreshPicker(if (many) null else uri(target))
        val state = StateRestorationTester(compose)
        val originals = if (many) listOf(source(), source(2)) else listOf(source())
        val sources = originals.map(::uri)
        state.setContent {
            picker.Host {
                PocketTheme(dark = true) {
                    ExtraScreen(ExtraTools.PHOTO_COMPRESS, {}, ::onSaved, sources, setup = dev.dheeraj.pocket.UploadSetup(kb = 30))
                }
            }
        }
        val action = if (many) "Fit 2 photos" else "Fit 1 photo"
        awaitText(action)
        compose.onNodeWithText(action).performClick()
        launch(if (many) "Save 2 files" else "Save", picker)
        val copies = ExtraShareProvider.outputRoot(app).walkTopDown()
            .filter { it.isFile && it.name.startsWith(id) }.sortedBy { it.name }.toList()
        val before = copies.map(File::readBytes)
        assertEquals(originals.size, before.size)
        originals.forEach { assertTrue(it.delete()) }
        state.emulateSavedInstanceStateRestore()
        assertTrue(picker.restored)
        if (many) {
            awaitText("Save 2 files")
            awaitText("$id-2 small.jpg")
            assertEquals(0, delivered.get())
            assertFalse(target.exists())
            before.zip(copies).forEach { (bytes, copy) -> assertArrayEquals(bytes, copy.readBytes()) }
        } else {
            compose.waitUntil(10_000L) { delivered.get() > 0 }
            assertEquals(1, delivered.get())
            assertArrayEquals(before.single(), target.readBytes())
        }
    }
}
