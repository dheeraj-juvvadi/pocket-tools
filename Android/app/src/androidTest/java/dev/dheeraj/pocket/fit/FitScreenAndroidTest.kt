package dev.dheeraj.pocket.fit

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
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
