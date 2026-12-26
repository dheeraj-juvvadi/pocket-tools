package dev.dheeraj.pocket.intelligence

import android.graphics.Bitmap
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dheeraj.pocket.ui.PocketTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextReaderTest {
    @get:Rule val compose = createComposeRule()
    private val original = "Workshop notes\nDesk 5\nSubmit draft on Monday.\nLunch at 13:00."
    private val image = Bitmap.createBitmap(240, 130, Bitmap.Config.ARGB_8888)
    private var copied: String? = null
    private var saved: TextCopy? = null

    private fun reader(summarise: suspend (String) -> Highlights) {
        compose.setContent {
            PocketTheme(dark = true) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) {
                    TextReader(image, original, false, { copied = it }, { saved = it }, summarise)
                }
            }
        }
        compose.onNodeWithText("Original").assertIsDisplayed()
    }

    @Test fun copyAndExportFollowSelectionWithoutChangingTheOriginal() {
        var calls = 0
        val lines = listOf("Submit draft on Monday.", "Lunch at 13:00.")
        reader {
            calls++
            Highlights(lines, "Workshop notes", true)
        }
        compose.onNodeWithText("Summarise").performClick()
        compose.onNodeWithText("Key lines · Gemini Nano").assertIsDisplayed()
        compose.onNodeWithText("Copy summary").performClick()
        compose.onNodeWithText("Save .txt").performClick()
        assertEquals(lines.joinToString("\n\n"), copied)
        assertEquals(TextCopy("Workshop notes - Summary.txt", copied!!), saved)
        compose.onNodeWithText("Show original").performClick()
        compose.onNodeWithText("Copy all").performClick()
        compose.onNodeWithText("Save .txt").performClick()
        assertEquals(original, copied)
        assertEquals(TextCopy("Workshop notes.txt", original), saved)
        compose.onNodeWithText("Show summary").performClick()
        compose.onNodeWithText("Summary").assertIsDisplayed()
        assertEquals(1, calls)
    }

    @Test fun cancellingKeepsTheOriginalCopyable() {
        reader { awaitCancellation() }
        compose.onNodeWithText("Summarise").performClick()
        compose.onNodeWithText("Save .txt").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Copy all").performClick()
        assertEquals(original, copied)
    }
}
