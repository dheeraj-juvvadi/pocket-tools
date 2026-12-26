package dev.dheeraj.pocket.photo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(app.cacheDir, "scan-camera/photo-interaction-" + System.nanoTime()).apply { mkdirs() }

    @Before fun openPhoto() {
        val file = File(folder, "photo.png")
        val bitmap = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(112, 144, 181))
            drawCircle(550f, 330f, 240f, Paint().apply { color = Color.rgb(236, 166, 126) })
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
        compose.setContent {
            PocketTheme(dark = true) {
                PhotoScreen(onBack = {}, onSaved = { _, _ -> }, initialUri = uri)
            }
        }
        compose.waitUntil(15_000L) {
            compose.onAllNodes(hasText("Light")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @After fun clean() {
        folder.deleteRecursively()
    }

    private fun choose(name: String) {
        compose.onNodeWithText(name).performScrollTo().performClick()
    }

    @Test fun changesCanBeComparedUndoneRedoneAndReset() {
        compose.onNodeWithContentDescription("Undo").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Increase Exposure").performClick()
        compose.onNodeWithText("+0.05 EV").assertIsDisplayed()
        compose.onNodeWithContentDescription("Compare before adjustments").performClick()
        compose.onNodeWithText("Before").assertIsDisplayed()
        compose.onNodeWithText("After").assertIsDisplayed()
        val divider = compose.onNodeWithContentDescription("Compare adjustments")
        divider.performSemanticsAction(SemanticsActions.SetProgress) { it(.75f) }
        divider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "75 percent original"))
        compose.onNodeWithContentDescription("Compare before adjustments").performClick()
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.onNodeWithText("0.00 EV").assertIsDisplayed()
        compose.onNodeWithContentDescription("Redo").performClick()
        compose.onNodeWithText("+0.05 EV").assertIsDisplayed()
        compose.onNodeWithContentDescription("Photo options").performClick()
        compose.onNodeWithText("Reset all edits").performClick()
        compose.onNodeWithText("0.00 EV").assertIsDisplayed()
        compose.onNodeWithContentDescription("Undo").assertIsEnabled()
    }

    @Test fun fullScreenInspectionReturnsToTheSameEdit() {
        compose.onNodeWithContentDescription("Increase Exposure").performClick()
        compose.onNodeWithContentDescription("Photo options").performClick()
        compose.onNodeWithText("Full-screen preview").performClick()
        compose.onNodeWithText("Light").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show editing tools").performClick()
        compose.onNodeWithText("+0.05 EV").assertIsDisplayed()
    }

    @Test fun cropRotateAndSelectOutputFormat() {
        choose("Crop")
        compose.onNodeWithContentDescription("Rotate 90 degrees clockwise").performClick()
        compose.onNodeWithText("800 × 1200").assertIsDisplayed()
        choose("1:1")
        compose.onNodeWithText("800 × 800").assertIsDisplayed()
        compose.onNode(hasText("Export") or hasContentDescription("Export photo")).performClick()
        compose.onNodeWithText("Export a copy").assertIsDisplayed()
        compose.onNodeWithText("800 × 800 px").assertIsDisplayed()
        choose("PNG")
        compose.onNodeWithText("Quality").assertDoesNotExist()
        choose("WebP")
        compose.onNodeWithText("Quality").assertExists()
        compose.onNodeWithText("Save copy").assertIsEnabled()
    }

    @Test fun individualHueAndLookStrengthRemainIndependent() {
        choose("Colour")
        choose("Mix")
        compose.onNodeWithContentDescription("Blue").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase Blue Hue").performScrollTo().performClick()
        compose.onNodeWithText("+1").assertExists()
        choose("Looks")
        choose("Silver")
        compose.onNodeWithText("Silver").assertIsSelected()
        compose.onNodeWithContentDescription("Decrease Intensity").performScrollTo().performClick()
        compose.onNodeWithText("99%").assertExists()
        choose("Colour")
        choose("Mix")
        compose.onNodeWithContentDescription("Blue").performScrollTo().performClick()
        compose.onNodeWithText("+1").assertExists()
    }
}
