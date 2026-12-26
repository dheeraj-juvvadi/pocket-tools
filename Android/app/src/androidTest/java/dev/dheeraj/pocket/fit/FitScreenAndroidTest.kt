package dev.dheeraj.pocket.fit

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import dev.dheeraj.pocket.extras.ExtraScreen
import dev.dheeraj.pocket.extras.ExtraShareProvider
import dev.dheeraj.pocket.extras.ExtraTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.File
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FitScreenAndroidTest {
    @get:Rule val compose = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "scan-camera/fit-ui-" + System.nanoTime()).apply { mkdirs() }

    @After fun cleanup() { folder.deleteRecursively() }

    private fun awaitText(text: String) {
        compose.waitUntil(15_000L) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun multiplePhotosShareOneDecimalMegabyteAllowance() = verifySet(together = true)
    @Test fun eachPhotoHasItsOwnAllowanceByDefault() = verifySet(together = false)

    private fun verifySet(together: Boolean) {
        val prefix = "Upload-" + System.nanoTime()
        val sources = (1..3).map { position ->
            val file = File(folder, "$prefix-$position.png")
            val bitmap = Bitmap.createBitmap(740, 600, Bitmap.Config.ARGB_8888)
            val random = java.util.Random(position.toLong())
            val pixels = IntArray(bitmap.width * bitmap.height) { i ->
                if (position == 2) Color.BLUE else Color.rgb(i % 255, random.nextInt(254), i % 141)
            }
            bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
        }
        compose.setContent {
            PocketTheme(dark = together) {
                ExtraScreen(ExtraTools.PHOTO_COMPRESS, {}, { _, _ -> }, sources, setup = dev.dheeraj.pocket.UploadSetup(kb = 100))
            }
        }
        awaitText("Fit 3 photos")
        if (together) compose.onNodeWithText("Together").performScrollTo().performClick()
        compose.onNode(hasText("MB") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithContentDescription("File limit").performTextReplacement("0.002")
        if (together) compose.onNodeWithText("Fit 3 photos").assertIsNotEnabled()
        compose.onNodeWithContentDescription("File limit").performTextReplacement("0.073")
        compose.onNodeWithText("Fit 3 photos").assertIsEnabled().performClick()
        awaitText("Save 3 files")
        if (together) {
            val first = hasText("$prefix-1 small.jpg") and hasClickAction()
            compose.waitUntil(5_000L) { compose.onAllNodes(first).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(first).performClick()
            awaitText("1 of 3")
            compose.onNodeWithText("Previous").assertIsNotEnabled()
            compose.onNodeWithText("Next").performClick()
            awaitText("2 of 3")
            compose.onNodeWithText("Next").performClick()
            awaitText("3 of 3")
            compose.onNodeWithText("Next").assertIsNotEnabled()
            compose.onNodeWithText("Previous").performClick()
            awaitText("2 of 3")
            compose.onNodeWithText("Done").performClick()
            awaitText("Save 3 files")
        }
        val outputs = ExtraShareProvider.outputRoot(app).walkTopDown()
            .filter { it.isFile && it.name.startsWith(prefix) && it.extension == "jpg" }.sortedBy { it.name }.toList()
        assertEquals(3, outputs.size)
        assertTrue(outputs.all { it.length() in 1 until 73_000L })
        if (together) assertTrue(outputs.sumOf { it.length() } in 1 until 73_000L)
        else assertTrue(outputs.sumOf { it.length() } > 73_000L)
        val blue = BitmapFactory.decodeFile(outputs[1].path)
        assertTrue(Color.blue(blue.getPixel(45, 45)) > 240)
        blue.recycle()
    }

    @Test fun staleOutputCannotBeSavedWhenLimitsOrDimensionsChange() {
        val file = File(folder, "photo.png")
        val bitmap = Bitmap.createBitmap(860, 620, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(33, 69, 133))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
        compose.setContent {
            PocketTheme(dark = false) { FitScreen(uri, {}, { _, _ -> }) }
        }
        awaitText("Under 100 KB")
        compose.onNodeWithText("50 KB").performScrollTo().performClick()
        awaitText("Under 50 KB")
        compose.onNodeWithText("Save copy").assertIsEnabled()
        compose.onNodeWithContentDescription("File limit").performTextReplacement("0")
        compose.onNodeWithText("Save copy").assertIsNotEnabled()
        compose.onNodeWithContentDescription("File limit").performTextReplacement("75")
        awaitText("Under 75 KB")
        compose.onNodeWithText("Exact pixels").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Width").performScrollTo().performTextReplacement("300")
        compose.onNodeWithContentDescription("Height").performScrollTo().performTextReplacement("400")
        compose.onNodeWithText("Crop to fill").performScrollTo().performClick()
        awaitText("300 × 400 px")
        compose.onNodeWithText("Save copy").assertIsEnabled()
    }
}
