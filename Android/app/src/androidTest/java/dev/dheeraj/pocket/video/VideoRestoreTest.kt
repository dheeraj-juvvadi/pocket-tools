package dev.dheeraj.pocket.video

import android.content.ContentValues
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.FreshPicker
import dev.dheeraj.pocket.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class VideoRestoreTest {
    @get:Rule val compose = createComposeRule()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val resolver = runner.targetContext.contentResolver

    private fun video(): Uri = requireNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "restore-" + UUID.randomUUID() + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))

    /** The reconstructed activity can receive a document result as soon as the launcher registers. */
    @Test fun resumesAnOutstandingDocumentRequestWithAFreshViewModel() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val source = video()
        val target = video()
        try {
            runner.context.assets.open("colour-test.mp4").use { input ->
                resolver.openOutputStream(source)!!.use { input.copyTo(it) }
            }
            val picker = FreshPicker(target)
            val delivered = AtomicInteger()
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                picker.Host {
                    PocketTheme(dark = true) {
                        VideoScreen("video-mute", {}, { uri, _ -> if (uri == target) delivered.incrementAndGet() }, source)
                    }
                }
            }
            compose.waitUntil(12_000L) { compose.onAllNodes(hasText("Save muted copy")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Save muted copy").performScrollTo().performClick()
            compose.waitUntil(3_000L) { picker.launched }
            restoration.emulateSavedInstanceStateRestore()
            compose.waitUntil(12_000L) {
                delivered.get() > 0 || compose.onAllNodes(hasText("isn’t open", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(picker.restored)
            assertEquals(1, delivered.get())
            val extractor = MediaExtractor()
            try {
                runner.targetContext.contentResolver.openAssetFileDescriptor(target, "r")!!.use { extractor.setDataSource(it) }
                assertEquals(1, extractor.trackCount)
                assertEquals("video/avc", extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
            } finally { extractor.release() }
        } finally {
            resolver.delete(target, null, null)
            resolver.delete(source, null, null)
        }
    }
}
