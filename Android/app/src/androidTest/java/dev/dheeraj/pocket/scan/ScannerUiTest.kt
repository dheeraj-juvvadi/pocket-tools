package dev.dheeraj.pocket.scan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dheeraj.pocket.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Enter through the real screen. A generated page also tests the system-camera fallback. */
@RunWith(AndroidJUnit4::class)
class ScannerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var model: ScannerModel

    private fun startScan(dark: Boolean = true) {
        compose.setContent {
            PocketTheme(dark = dark) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val scanner = viewModel<ScannerModel>()
                    SideEffect { model = scanner }
                    ScannerScreen(onBack = {}, onSaved = { _, _ -> })
                }
            }
        }
        compose.onNodeWithText("Auto scan").assertIsDisplayed()
        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.onNodeWithText("Photos").assertIsDisplayed()
        val store = compose.runOnIdle { model.storage }
        val uri = store.cameraUri()
        val image = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.DKGRAY)
            val ink = Paint().also { it.color = Color.WHITE }
            drawRect(42f, 46f, 440f, 594f, ink)
            ink.color = Color.BLACK
            ink.textSize = 30f
            drawText("Invoice 421", 96f, 128f, ink)
            ink.textSize = 20f
            drawText("16 December", 96f, 174f, ink)
        }
        requireNotNull(compose.activity.contentResolver.openOutputStream(uri)).use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
        compose.runOnIdle { model.importImages(listOf(uri), InputSource.SystemCamera) }
        compose.waitUntil(10_000) { model.work == null && model.book.pages.size == 1 }
        compose.onNodeWithText("Page 1 of 1").assertIsDisplayed()
    }

    @Test fun captureArtSupportsTapAndUpwardSwipeWithoutOpeningForADownwardDrag() {
        var requests = 0
        var automatic = 0
        var files = 0
        val sources = CaptureActions({ automatic++ }, { requests++ }, {}, { files++ })
        compose.setContent {
            PocketTheme(dark = false) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    EmptyScanner(sources, wide = false, back = {}, canUndo = false, undo = {})
                }
            }
        }
        val objectNode = compose.onNodeWithContentDescription("Document scanner")
        objectNode.performTouchInput {
            swipe(center - Offset(0f, height * .3f), center + Offset(0f, height * .3f), durationMillis = 260)
        }
        compose.runOnIdle { assertEquals(0, requests) }
        objectNode.performTouchInput {
            swipe(center + Offset(0f, height * .34f), center - Offset(0f, height * .34f), durationMillis = 260)
        }
        compose.runOnIdle { assertEquals(1, automatic) }
        objectNode.performClick()
        compose.onNodeWithText("Camera").performClick()
        compose.onNodeWithText("Auto scan").performClick()
        compose.onNodeWithText("Files").performClick()
        compose.runOnIdle {
            assertEquals(1, requests)
            assertEquals(3, automatic)
            assertEquals(1, files)
        }
    }

    @Test fun compareShowsTheOriginalWithoutChangingTheSelectedEdit() {
        startScan(dark = false)
        compose.onNodeWithText("Enhance").performClick()
        compose.onNodeWithText("Clean").performClick()
        compose.onNodeWithContentDescription("Show original").performClick()
        compose.onNodeWithContentDescription("Original preview").assertIsDisplayed()
        compose.onNodeWithContentDescription("Show edits").performClick()
        compose.onNodeWithContentDescription("Clean preview").assertIsDisplayed()
        compose.onNodeWithText("Apply").performClick()
        compose.runOnIdle { assertEquals(Finish.Paper, model.book.current?.finish) }
    }

    @Test fun gesturesFiltersAndRotationEditTheSelectedPage() {
        startScan()
        compose.onNodeWithText("Crop").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasContentDescription("Top left corner")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Top left corner").performTouchInput {
            swipe(center, center + Offset(52f, 62f), durationMillis = 300)
        }
        compose.onNodeWithText("Apply").performClick()
        compose.runOnIdle {
            val corner = requireNotNull(model.book.current).crop.points.first()
            assertTrue("Corner should follow the finger, got $corner", corner.x > 0f && corner.y > 0f)
        }
        compose.onNodeWithText("Rotate").performClick()
        compose.runOnIdle { assertEquals(1, model.book.current?.turns) }
        compose.onNodeWithText("Enhance").performClick()
        compose.onNodeWithText("Ink").performClick()
        compose.onNodeWithText("Apply").performClick()
        compose.runOnIdle { assertEquals(Finish.Ink, model.book.current?.finish) }
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.runOnIdle { assertEquals(Finish.Original, model.book.current?.finish) }
    }

    @Test fun automaticCropSkipsManuallyEditedPagesAndCanBeUndoneTogether() {
        startScan()
        val manual = Crop.Full.move(0, Corner(.12f, .17f))
        compose.runOnIdle {
            model.duplicate()
            model.change(model.book.current!!.copy(crop = manual))
        }
        compose.onNodeWithContentDescription("Page options").performClick()
        compose.onNodeWithText("Auto-crop pages").performClick()
        compose.waitUntil(10_000) { model.work == null }
        compose.runOnIdle {
            assertTrue(model.book.pages[0].crop != Crop.Full)
            assertEquals(manual, model.book.pages[1].crop)
        }
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.runOnIdle {
            assertEquals(Crop.Full, model.book.pages[0].crop)
            assertEquals(manual, model.book.pages[1].crop)
        }
    }

    @Test fun pagerKeepsTheRightSelectionWhileItsPageCountChanges() {
        startScan()
        repeat(3) {
            compose.runOnIdle { model.duplicate() }
            compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
            compose.runOnIdle { model.remove() }
            compose.onNodeWithText("Page 1 of 1").assertIsDisplayed()
            compose.runOnIdle { model.undo() }
            compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
            compose.runOnIdle { model.move(1, 0) }
            compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
            compose.runOnIdle { model.remove() }
            compose.onNodeWithText("Page 1 of 1").assertIsDisplayed()
        }
    }

    @Test fun duplicateReorderRemoveUndoAndReviewExportSettings() {
        startScan()
        compose.onNodeWithContentDescription("Page options").performClick()
        compose.onNodeWithText("Duplicate").performClick()
        compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
        val selected = compose.runOnIdle { model.book.current!!.key }
        compose.onNodeWithContentDescription("Page options").performClick()
        compose.onNodeWithText("Move earlier").performClick()
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
        compose.runOnIdle { assertEquals(selected, model.book.pages.first().key) }
        compose.onNodeWithContentDescription("Page options").performClick()
        compose.onNodeWithText("Remove page").performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText("Page 1 of 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Undo").performClick()
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
        compose.onNodeWithText("Save PDF").performClick()
        compose.onNodeWithText("A4").performScrollTo().performClick()
        compose.onNodeWithText("Compact file").performScrollTo().performClick()
        compose.onNodeWithText("Searchable text").performScrollTo().performClick()
        compose.onNodeWithText("Save PDF · 2 pages").performScrollTo().assertIsEnabled()
    }
}
