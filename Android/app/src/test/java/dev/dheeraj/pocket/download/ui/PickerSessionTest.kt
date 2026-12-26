package dev.dheeraj.pocket.download.ui

import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.EngineException
import dev.dheeraj.pocket.download.engine.MediaCollection
import dev.dheeraj.pocket.download.engine.MediaItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerSessionTest {
    private class Source : PickerSource {
        var free = 90_000_000L
        var lookups = 0
        val accepted = mutableListOf<MediaPick>()
        var inspect: suspend (String) -> List<MediaItem> = { listOf(film(video(1080, 44_087_034), sound)) }
        var resolve: suspend (MediaItem) -> MediaItem = { it.copy(qualities = listOf(video(720))) }
        var onEnqueue: suspend (MediaPick) -> Unit = {}

        override suspend fun inspect(text: String): MediaCollection {
            lookups++
            return MediaCollection("Blender Open Movies", inspect.invoke(text))
        }

        override suspend fun resolve(item: MediaItem) = resolve.invoke(item)
        override suspend fun availableBytes() = free
        override suspend fun enqueue(pick: MediaPick) {
            onEnqueue(pick)
            accepted += pick
        }
    }

    private suspend fun waitFor(predicate: () -> Boolean) {
        withTimeout(5_000) { while (!predicate()) delay(3) }
    }

    private fun withPicker(
        source: Source = Source(), link: String? = "https://media.example.org/movie.mp4",
        audio: Boolean = false, block: suspend CoroutineScope.(PickerSession, Source) -> Unit
    ) = runBlocking {
        val picker = PickerSession(this, source, link, audio, 1080)
        try {
            block(picker, source)
        } finally {
            picker.close()
        }
    }

    @Test fun manualEntryIsIdleUntilSubmissionAndCanRecoverFromAnInvalidLink() = withPicker(link = null) { picker, api ->
        assertEquals(0, api.lookups)
        api.inspect = { throw EngineException(EngineError.INVALID_LINK, "private details") }
        picker.edit("not a link")
        assertEquals(0, api.lookups)
        picker.inspect(picker.text)
        waitFor { !picker.reading }
        assertEquals(EngineError.INVALID_LINK, picker.linkError)
        api.inspect = { listOf(film(sound)) }
        picker.inspect("https://media.example.org/sound.m4a")
        waitFor { picker.canQueue }
        assertNull(picker.linkError)
        assertEquals("Audio", picker.choice?.reading)
    }

    @Test fun aSharedLinkIsInspectedOnceAndRepeatedSavesCannotDuplicateIt() = withPicker(audio = true) { picker, api ->
        waitFor { picker.canQueue }
        assertEquals(1, api.lookups)
        assertEquals("Audio", picker.choice?.reading)
        picker.enqueue()
        picker.enqueue()
        waitFor { picker.queued }
        picker.enqueue()
        assertEquals(listOf(sound), api.accepted.map { it.quality })
    }

    @Test fun newInspectionCancelsOldWorkAndCannotPublishItsResult() {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val api = Source().apply {
            inspect = {
                started.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        withPicker(api) { picker, _ ->
            withTimeout(5_000) { started.await() }
            api.inspect = { listOf(film(video(360))) }
            picker.inspect("https://media.example.org/another.mp4")
            waitFor { picker.canQueue && stopped.isCompleted }
            assertEquals("360p", picker.choice?.reading)
            assertNull(picker.linkError)
        }
    }

    @Test fun playlistWorkIsBoundedAndUncheckingCancelsTheCorrespondingRequests() {
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val api = Source().apply {
            inspect = { List(6) { film(id = it.toString()) } }
            resolve = { item ->
                started += item.id
                try {
                    release.await()
                    item.copy(qualities = listOf(video(720)))
                } finally {
                    stopped += item.id
                }
            }
        }
        withPicker(api) { picker, _ ->
            waitFor { started.isNotEmpty() }
            assertEquals(listOf("0"), started)
            picker.select(picker.rows.indices.toSet())
            waitFor { started.size >= 2 }
            assertEquals(2, started.size)
            picker.enqueue()
            assertFalse(picker.canQueue)
            picker.select(setOf(4))
            waitFor { stopped.size == 2 && "4" in started }
            release.complete(Unit)
            waitFor { picker.canQueue }
            picker.enqueue()
            waitFor { picker.queued }
            assertEquals(4, api.accepted.single().index)
            assertEquals(3, started.size)
        }
    }

    @Test fun anUnavailableItemCanBeSkippedWithoutChangingTheOtherSelectedQuality() {
        val api = Source().apply {
            inspect = { listOf(film(video(480), video(1080), sound), film(id = "protected")) }
            resolve = { throw EngineException(EngineError.PROTECTED) }
        }
        withPicker(api) { picker, _ ->
            waitFor { picker.canQueue }
            picker.choose(1)
            picker.toggle(1)
            waitFor { picker.rows[1].error != null }
            assertFalse(picker.canQueue)
            assertFalse(checkNotNull(picker.rows[1].error).canRetry)
            picker.toggle(1)
            waitFor { picker.canQueue }
            assertEquals("480p", picker.choice?.reading)
        }
    }

    @Test fun aTemporaryFailureCanBeRetriedWithoutRepeatingInspection() {
        val api = Source().apply {
            inspect = { listOf(film()) }
            resolve = { throw EngineException(EngineError.TIMEOUT) }
        }
        withPicker(api) { picker, _ ->
            waitFor { picker.rows.singleOrNull()?.error == EngineError.TIMEOUT }
            api.resolve = { it.copy(qualities = listOf(video(720))) }
            picker.retry(0)
            waitFor { picker.canQueue }
            assertEquals(1, api.lookups)
        }
    }

    @Test fun aChangeInFreeSpaceIsCheckedAgainBeforeEnqueuing() = withPicker { picker, api ->
        waitFor { picker.canQueue }
        api.free = 52_000_000
        picker.enqueue()
        waitFor { picker.tooLarge && !picker.saving }
        assertTrue(api.accepted.isEmpty())
        picker.choose(0)
        assertTrue(picker.canQueue)
    }

    @Test fun partialSubmissionRetainsOnlyUnacceptedRowsForTheNextAttempt() {
        val api = Source().apply {
            inspect = { List(3) { film(video(720), id = it.toString()) } }
            onEnqueue = { if (it.index == 1) throw EngineException(EngineError.STORAGE) }
        }
        withPicker(api) { picker, _ ->
            waitFor { picker.canQueue }
            picker.select(setOf(2, 1, 0))
            waitFor { picker.canQueue }
            picker.enqueue()
            waitFor { picker.canQueue && picker.submitError != null }
            assertEquals(setOf(1, 2), picker.selected)
            api.onEnqueue = {}
            picker.enqueue()
            waitFor { picker.queued }
            assertEquals(listOf(0, 1, 2), api.accepted.map { it.index })
        }
    }
}
