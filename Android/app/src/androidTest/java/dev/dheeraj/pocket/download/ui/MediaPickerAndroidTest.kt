package dev.dheeraj.pocket.download.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dheeraj.pocket.download.engine.DownloadRecord
import dev.dheeraj.pocket.download.engine.DownloadState
import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.EngineException
import dev.dheeraj.pocket.download.engine.MediaCollection
import dev.dheeraj.pocket.download.engine.MediaItem
import dev.dheeraj.pocket.download.engine.Plan
import dev.dheeraj.pocket.download.engine.Quality
import dev.dheeraj.pocket.download.engine.Quality.Kind
import dev.dheeraj.pocket.ui.PocketTheme
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaPickerAndroidTest {
    @get:Rule val compose = createComposeRule()
    private val link = "https://media.example.org/charge.mp4"

    private fun video(height: Int, bytes: Long) = Quality(
        id = height.toString(), kind = Kind.VIDEO, label = "${height}p", height = height, fps = 24.0,
        fileExtension = "mp4", codec = "H.264", bytes = bytes, plan = Plan.File(link, null)
    )
    private val audio = Quality(
        id = "140", kind = Kind.AUDIO, label = "Audio 129 kbps", bytes = 4_253_263,
        fileExtension = "m4a", codec = "AAC", plan = Plan.File("https://media.example.org/audio.m4a", null)
    )
    private val item = MediaItem(
        "charge", "CHARGE", "Blender Studio", link, durationSeconds = 263.0,
        qualities = listOf(
            video(360, 8_939_667), video(480, 12_582_588), video(720, 18_749_974),
            video(1080, 44_087_034), video(1440, 62_379_388), video(2160, 122_834_332), audio
        )
    )

    @Test fun rulerSupportsTalkBackKeyboardLabelJumpsAndDragInBothDirections() {
        val choices = qualityChoices(mapOf(0 to item.copy(qualities = item.qualities.dropLast(1))))
        val changes = mutableListOf<Int>()
        compose.setContent {
            var index by remember { mutableIntStateOf(3) }
            PocketTheme(true) { QualityRuler(choices, index, onChoose = { index = it; changes += it }) }
        }
        val ruler = compose.onNodeWithContentDescription("Quality")
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(3f, 0f..5f, 4))
        ruler.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(4.8f)) }
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(5f, 0f..5f, 4))
        ruler.performSemanticsAction(SemanticsActions.RequestFocus)
        ruler.performKeyInput { pressKey(Key.DirectionLeft) }
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(4f, 0f..5f, 4))
        compose.onNodeWithContentDescription("720p", substring = true).performClick().assertIsSelected()
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(2f, 0f..5f, 4))
        ruler.performTouchInput { swipeRight(durationMillis = 400) }
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(5f, 0f..5f, 4))
        ruler.performTouchInput { swipeLeft(durationMillis = 400) }
        ruler.assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..5f, 4))
        compose.runOnIdle { assertTrue(changes.zipWithNext().all { (before, after) -> before != after }) }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private open inner class LocalSource(val items: List<MediaItem>) : PickerSource {
        var reads = 0
        override suspend fun inspect(text: String): MediaCollection {
            reads++
            return MediaCollection("Blender Open Movies", items)
        }
        override suspend fun resolve(item: MediaItem) = item
        override suspend fun availableBytes() = 12_378_000_000L
        override suspend fun enqueue(pick: MediaPick) = error("Tests never enqueue a real file")
    }

    @Test fun manualEntryDoesNotInspectUntilSubmissionAndSwitchingAudioRestoresVideo() {
        val source = LocalSource(listOf(item))
        var saved: Quality? = null
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, null, false, 1080) }
            PocketTheme(true) { PickerContent(session, {}, { saved = session.choice?.picks?.get(0)?.quality }) }
        }
        compose.onNodeWithText("Paste link").assertIsDisplayed()
        compose.onNodeWithContentDescription("Video or audio link").performTextInput(link)
        compose.runOnIdle { assertEquals(0, source.reads) }
        compose.onNodeWithText("Check link").performClick()
        waitForText("Save · 44.1 MB")
        compose.onNodeWithContentDescription("Quality").performTouchInput { swipeRight(durationMillis = 350) }
        compose.onNodeWithText("Save · 123 MB").assertIsDisplayed()
        compose.onNodeWithContentDescription("720p", substring = true).performClick()
        compose.onNodeWithText("Audio").performClick()
        compose.onNodeWithText("Save audio · 4.3 MB").assertIsDisplayed()
        compose.onNodeWithContentDescription("Quality").assertDoesNotExist()
        compose.onNodeWithText("Video").performClick()
        compose.onNodeWithText("Save · 18.7 MB").performClick()
        compose.runOnIdle { assertEquals(720, saved?.height) }
    }

    @Test fun largeTextOnShortDisplaysKeepsTheSelectedStopAboveSave() {
        val source = LocalSource(listOf(item.copy(title = "CHARGE - Blender Open Movie")))
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, false, 1080) }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                Box(Modifier.requiredSize(320.dp, 592.dp)) {
                    PocketTheme(false) { PickerContent(session, {}, {}) }
                }
            }
        }
        waitForText("Save · 44.1 MB")
        val stop = compose.onNodeWithContentDescription("1080p", substring = true)
        val destination = compose.onNodeWithText("Downloads", substring = true)
        stop.assertIsSelected()
        assertTrue(stop.getUnclippedBoundsInRoot().bottom <= destination.getUnclippedBoundsInRoot().top)
    }

    @Test fun sharedPlaylistUsesOnlyResolvedSelectionsAndShowsTheRealLimit() {
        val second = item.copy(id = "short", title = "Second clip", qualities = listOf(video(720, 18_749_974)))
        val source = LocalSource(listOf(item, second))
        var picked = emptyList<MediaPick>()
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, false, 1080) }
            PocketTheme(false) { PickerContent(session, {}, { picked = session.choice?.picks?.values.orEmpty().toList() }) }
        }
        waitForText("Save · 44.1 MB")
        compose.onNodeWithText("2 videos").performClick()
        compose.onNodeWithText("Select all").performClick()
        waitForText("2 selected · 1080p · 62.8 MB")
        compose.onNodeWithText("720p max", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Use selection").performClick()
        compose.onNodeWithText("Save 2 · 62.8 MB").performClick()
        compose.runOnIdle {
            assertEquals(1, source.reads)
            assertEquals(listOf(1080, 720), picked.map { it.quality.height })
        }
    }

    @Test fun abandoningASelectionOrLinkEditRestoresTheLastChoice() {
        val source = LocalSource(listOf(item, item.copy(id = "another", title = "Another clip")))
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, false, 1080) }
            PocketTheme(true) { PickerContent(session, {}, {}) }
        }
        waitForText("Save · 44.1 MB")
        compose.onNodeWithContentDescription("720p", substring = true).performClick()
        compose.onNodeWithText("2 videos").performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Use selection").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Edit link").performClick()
        compose.onNodeWithContentDescription("Clear link").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Use selection").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        waitForText("Save · 18.7 MB")
        compose.runOnIdle { assertEquals(1, source.reads) }
    }

    @Test fun videoOnlySourceHasNoInventedSoundTrackRulerOrSize() {
        val original = video(720, 1).copy(bytes = null)
        val source = LocalSource(listOf(item.copy(qualities = listOf(original))))
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, true, 0) }
            PocketTheme(true) { PickerContent(session, {}, {}) }
        }
        waitForText("Save video")
        compose.onNodeWithText("Size unknown", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Audio alone", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Audio").assertDoesNotExist()
        compose.onNodeWithContentDescription("Quality").assertDoesNotExist()
        compose.onNodeWithText("Save video").assertIsEnabled()
    }

    @Test fun protectedErrorsNeverShowRawDetailsOrOfferSignInOrRetry() {
        val source = object : LocalSource(emptyList()) {
            override suspend fun inspect(text: String): MediaCollection =
                throw EngineException(EngineError.PROTECTED, "private diagnostic")
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, false, 1080) }
            PocketTheme(true) { PickerContent(session, {}, {}) }
        }
        waitForText(EngineError.PROTECTED.message)
        compose.onNodeWithText("private diagnostic", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Sign in").assertDoesNotExist()
        compose.onNodeWithText("Paste link").assertIsEnabled()
    }

    @Test fun cancelStopsInspectionAndRestoresEditableLink() {
        val stopped = CompletableDeferred<Unit>()
        val source = object : LocalSource(emptyList()) {
            override suspend fun inspect(text: String): MediaCollection {
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val session = remember { PickerSession(scope, source, link, false, 1080) }
            PocketTheme(false) { PickerContent(session, {}, {}) }
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { stopped.isCompleted }
        compose.onNodeWithText(link).assertIsDisplayed()
        compose.onNodeWithText("Check link").assertIsEnabled()
    }

    @Test fun queueActionsBelongToTheCorrectFile() {
        val working = DownloadRecord(
            "current", "CHARGE", item.source, link, null, Kind.VIDEO, "1080p", "mp4",
            DownloadState.RUNNING, createdAt = 1000
        )
        val failed = working.copy(
            id = "earlier", title = "Spring", state = DownloadState.FAILED, error = EngineError.OFFLINE
        )
        val complete = working.copy(
            id = "done", title = "Sintel", state = DownloadState.COMPLETED, bytes = 44_087_034,
            contentUri = "content://media/external/downloads/1"
        )
        val actions = mutableListOf<Pair<String, QueueAction>>()
        compose.setContent {
            PocketTheme(true) {
                QueueContent(
                    listOf(working, failed, complete), {}, {},
                    { record, action -> actions += record.id to action }, {}
                )
            }
        }
        compose.onNodeWithContentDescription("Cancel download of CHARGE").performClick()
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.onNodeWithText("Sintel").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Share Sintel").performClick()
        compose.onNodeWithContentDescription("Options for Sintel").performClick()
        compose.onNodeWithText("Video tools").performClick()
        compose.runOnIdle {
            assertEquals(listOf(
                "current" to QueueAction.Cancel, "earlier" to QueueAction.Retry, "done" to QueueAction.Open,
                "done" to QueueAction.Share, "done" to QueueAction.Trim
            ), actions)
        }
    }

    @Test fun thumbnailDecoderBoundsMemoryAndIgnoresNonWebLinks() {
        val picture = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val data = ByteArrayOutputStream()
        try {
            picture.eraseColor(android.graphics.Color.DKGRAY)
            assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, data))
        } finally {
            picture.recycle()
        }
        val row = checkNotNull(MediaArtwork.decode(data.toByteArray(), large = false))
        assertTrue(row.width <= 384)
        row.recycle()
        assertNull(MediaArtwork.decode(ByteArray(64), large = true))
        assertNull(runBlocking { MediaArtwork.load("content://media/external/images/1", false) })
        assertNull(runBlocking { MediaArtwork.load("file://media.example.org/thumbnail.jpg", false) })
    }
}
