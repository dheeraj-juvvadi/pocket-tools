package dev.dheeraj.pocket.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.fit.FitEngine
import dev.dheeraj.pocket.fit.FitLimit
import dev.dheeraj.pocket.photo.Dimensions
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoSaveAndroidTest {
    @get:Rule val compose = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "scan-camera/save-test-" + System.nanoTime()).apply { mkdirs() }
    private fun uri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
    private fun empty(name: String) = File(folder, name).apply { createNewFile() }

    @After fun cleanup() { folder.deleteRecursively() }

    private fun source(): File {
        val file = File(folder, "camera.jpg")
        val random = Random(391)
        val bitmap = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(IntArray(600 * 400) { random.nextInt() or -0x1000000 }, 0, 600, 0, 0, 600, 400)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 93, it)) }
        bitmap.recycle()
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_MAKE, "Test camera")
            saveAttributes()
        }
        return file
    }

    @Test fun exactOriginalPreservesMetadataAndRejectsExistingAndAliasedFiles() {
        val input = source()
        val original = input.readBytes()
        val destination = empty("exact.jpg")
        savePhotoOriginal(app.contentResolver, uri(input), uri(destination), destination.name, null)
        assertArrayEquals(original, destination.readBytes())
        val alias = uri(input).buildUpon().appendQueryParameter("name", "alias").build()
        for (forbidden in listOf(uri(input), alias, uri(destination))) {
            assertTrue(runCatching {
                savePhotoOriginal(app.contentResolver, uri(input), forbidden, input.name, input.length())
            }.exceptionOrNull() is FitLimit)
        }
        assertArrayEquals(original, input.readBytes())
        assertArrayEquals(original, destination.readBytes())
    }

    @Test fun proofMatchesSavedDimensionsAndBytesForManualAndFittedCopies() = runBlocking {
        val input = source()
        val original = input.readBytes()
        val loaded = FitEngine.open(app.contentResolver, uri(input))
        assertEquals(Dimensions(400, 600), loaded.photo.size)
        for (plan in listOf(PhotoSavePlan(quality = 73, edge = 300), PhotoSavePlan(limitKB = 20))) {
            val proof = preparePhotoCopy(app, loaded, plan)
            try {
                val destination = empty("copy-${plan.limitKB}.jpg")
                assertTrue(runCatching { proof.deliver(app, uri(input), uri(input), input.name) }.exceptionOrNull() is FitLimit)
                proof.deliver(app, uri(input), uri(destination), destination.name)
                assertEquals(proof.bytes, destination.length())
                val decoded = BitmapFactory.decodeFile(destination.path)
                assertEquals(proof.size, Dimensions(decoded.width, decoded.height))
                assertTrue(proof.preview.sameAs(decoded))
                if (plan.limitKB == null) assertEquals(Dimensions(200, 300), proof.size)
                else assertTrue(destination.length() in 1L..19_999L)
                assertNull(ExifInterface(destination).getAttribute(ExifInterface.TAG_MAKE))
                decoded.recycle()
            } finally { proof.release(app.cacheDir) }
        }
        assertArrayEquals(original, input.readBytes())
    }

    @Test fun eachSliderSwitchesToCopyAndResetRestoresOriginal() {
        val file = source()
        val tile = MediaTile(MediaEntry("photo", file.name, "photo", file.length(), 1), local = uri(file))
        compose.setContent {
            PocketTheme(dark = true) {
                PhotoSaveSheet(tile, { _, _ -> error("Unexpected Mac preview") }, null, null, false, {}, { error("Unexpected transfer") })
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Quality")).fetchSemanticsNodes().isNotEmpty() }
        for ((label, position) in listOf("Quality" to 76f, "Dimensions" to 300f, "Size limit" to 4f)) {
            compose.onNodeWithText("Save original").assertIsEnabled()
            compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.SetProgress) { it(position) }
            compose.onNodeWithText("Save copy").assertExists()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Save copy") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Reset").performScrollTo().performClick()
            compose.onNodeWithText("Save original").assertIsEnabled()
        }
    }

    @Test fun editingTheMacPreviewNeverRequestsTheOriginal() {
        val file = source()
        val bytes = file.readBytes()
        val preview = PreviewData(bytes, requireNotNull(decodePreview(bytes, 600)), "test")
        val tile = MediaTile(MediaEntry("mac", "camera.heic", "photo", 7_512_560, 1))
        var requests = 0
        compose.setContent {
            PocketTheme(dark = false) {
                PhotoSaveSheet(tile, { _, _ -> uri(file) }, preview, null, true, {}, { requests++ })
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Quality")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("7.51 MB", substring = true).assertExists()
        compose.onNodeWithText("Mobile data charges", substring = true).assertExists()
        compose.onNodeWithContentDescription("Quality").performSemanticsAction(SemanticsActions.SetProgress) { it(65f) }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Save copy") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("JPEG from preview", substring = true).assertExists()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithText("Reset").performScrollTo().performClick()
        compose.onNodeWithText("Save original").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
