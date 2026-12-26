package dev.dheeraj.pocket

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.extras.ExtraScreen
import dev.dheeraj.pocket.extras.ExtraShareProvider
import dev.dheeraj.pocket.extras.ExtraTools
import dev.dheeraj.pocket.ui.PocketTheme
import dev.dheeraj.pocket.ui.ToolsScreen
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ToolSearchAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun toolPicturesReuseOneDecodedPreviewAndRespectTheCacheBudget() = kotlinx.coroutines.runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val art = dev.dheeraj.pocket.ui.ToolArt(app.resources)
        art.warmTools(ToolCatalog.all.size)
        val first = art.load("video")
        val second = art.load("video")
        assertTrue(first === second)
        assertTrue(first.width in 64..144)
        assertEquals(first.height,first.width)
        assertTrue(art.bytes in 1..(1024 * 1024))
        assertTrue(!first.isRecycled)
    }

    @Test fun photoSearchAppliesAllSettingsAndKeepsTheContentsOfWidePhotos() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val id = "Search-" + System.nanoTime()
        val folder = File(app.cacheDir, "scan-camera/$id").apply { mkdirs() }
        try {
            val sources = (1..2).map {
                val source = File(folder,"$id-$it.png")
                val image = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
                image.eraseColor(if (it == 1) Color.RED else Color.BLUE)
                source.outputStream().use { stream -> assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,stream)) }
                image.recycle()
                FileProvider.getUriForFile(app,app.packageName + ".fileprovider",source)
            }
            compose.setContent {
                PocketTheme(dark = true) {
                    var result by remember { mutableStateOf<ToolMatch?>(null) }
                    val match = result
                    if (match == null) {
                        val store = androidx.lifecycle.viewmodel.compose.viewModel<PocketStore>()
                        ToolsScreen(store, {}) { result = it }
                    } else {
                        check(match.tool.id == "fit")
                        ExtraScreen(ExtraTools.PHOTO_COMPRESS, {}, { _, _ -> }, sources, setup = match.setup)
                    }
                }
            }
            compose.onNode(hasSetTextAction()).performTextReplacement("300x400 0.075 MB total")
            compose.onNodeWithText("Under 0.075 MB in total",substring = true).performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Fit 2 photos")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Together").assertIsSelected()
            compose.onNodeWithContentDescription("File limit").assertTextContains("0.075")
            compose.onNodeWithText("300 × 400 px").assertExists()
            compose.onNodeWithText("Fit 2 photos").performClick()
            compose.waitUntil(12_000) { compose.onAllNodes(hasText("Save 2 files")).fetchSemanticsNodes().isNotEmpty() }
            val results = ExtraShareProvider.outputRoot(app).walkTopDown().filter { it.name.startsWith(id) }.toList()
            assertEquals(2,results.size)
            assertTrue(results.sumOf { it.length() } in 1 until 75_000L)
            for (output in results) {
                val decoded = BitmapFactory.decodeFile(output.path)
                assertEquals(300,decoded.width)
                assertEquals(400,decoded.height)
                assertTrue(Color.green(decoded.getPixel(10,10)) > 240)
                assertTrue(Color.green(decoded.getPixel(150,200)) < 20)
                decoded.recycle()
            }
        } finally { folder.deleteRecursively() }
    }
}
