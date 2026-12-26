package dev.dheeraj.pocket.sync

import androidx.compose.ui.graphics.ImageBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoDeliveryAndroidTest {
    private fun preview(edge: Int, less: Boolean) = PreviewData(byteArrayOf(1), ImageBitmap(edge, edge), "test", less)

    @Test fun showsTheFirstPreviewBeforeRequestingTheLargerOne() = runBlocking {
        val low = preview(8, true)
        val high = preview(16, false)
        val shown = mutableListOf<PreviewData>()
        val calls = mutableListOf<Boolean>()
        assertTrue(deliverPhoto(false, true, true, null, { hd ->
            calls += hd
            if (hd) {
                assertSame(low, shown.single())
                high
            } else low
        }, { shown += it }))
        assertEquals(listOf(false, true), calls)
        assertEquals(listOf(low, high), shown)
    }

    @Test fun anUnavailableOrSmallerUpgradeNeverReplacesDisplayedPixels() = runBlocking {
        val low = preview(12, true)
        val fallback = preview(12, true)
        assertFalse(deliverPhoto(false, true, true, low, { fallback }, { fail("Replaced with fallback") }))
        assertFalse(deliverPhoto(false, true, true, low, { preview(8, false) }, { fail("Downgraded") }))
        assertFalse(deliverPhoto(false, true, false, low, { throw AssertionError("Disallowed detail request") }, { fail() }))
        assertTrue(deliverPhoto(false, false, false, low, { throw AssertionError("No detail exists") }, { fail() }))
    }

    @Test fun aLateReplyAfterASwipeIsDiscardedEvenIfTheReaderIgnoresCancellation() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val low = preview(8, true)
        val high = preview(16, false)
        val shown = mutableListOf<PreviewData>()
        val job = launch {
            deliverPhoto(false, true, true, null, { hd ->
                if (!hd) low else {
                    reading.complete(Unit)
                    withContext(NonCancellable) { resume.await() }
                    high
                }
            }, { shown += it })
        }
        reading.await()
        job.cancel()
        resume.complete(Unit)
        job.cancelAndJoin()
        assertEquals(listOf(low), shown)
    }

    @Test fun aClipGoesDirectlyToThePlayerAndDoesNotFetchAnOriginal() = runBlocking {
        val clip = PreviewData(byteArrayOf(1, 2, 3), null, "test")
        var requests = 0
        var displayed: PreviewData? = null
        assertTrue(deliverPhoto(true, true, true, null, { hd ->
            requests++
            assertTrue(hd)
            clip
        }, { displayed = it }))
        assertEquals(1, requests)
        assertSame(clip, displayed)
        assertTrue(deliverPhoto(true, true, true, displayed, { throw AssertionError("Duplicate clip request") }, { fail() }))
        assertFalse(deliverPhoto(true, false, true, null, { throw AssertionError("Missing clip") }, { fail() }))
    }

    @Test fun pagingAndCatalogInsertionsRetainTheOpenIdAndReturnOffset() = runBlocking {
        fun items(first: Int, count: Int) = List(count) { index ->
            MediaTile(MediaEntry((first + index).toString(), "IMG.jpg", "photo", 4096, 1L))
        }
        val photos = OpenPhotos(items(0, 144), 0, 150_000, 130, library = true) { first ->
            // Three new items appeared at the front while viewing.
            PhotoWindow(MediaShelf(items(first - 3, 144), 150_003), first)
        }
        photos.around(130)
        assertEquals("130", photos.tile(130)?.item?.id)
        assertEquals(133, photos.position)
        assertEquals(150_000, photos.pages)
        photos.page = 222
        photos.around(222)
        assertEquals("222", photos.window().at(photos.position)?.item?.id)
        assertEquals(225, photos.position)
        assertTrue(photos.moved)
    }
}
