package dev.dheeraj.pocket.sync

import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.ui.PocketTheme
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalleryRenderingAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext

    private fun report(line: String) {
        if (InstrumentationRegistry.getArguments().getString("measureGallery") == "true")
            runner.sendStatus(0, Bundle().apply { putString("stream", "\n$line\n") })
    }

    @Test fun smallerResponsesCannotDowngradeAnExistingCover() {
        val cache = GalleryThumbnails()
        val key = GalleryThumbnails.Key("test", 1, null, Uri.parse("content://test/1"), false, 0)
        val larger = ImageBitmap(320, 160)
        cache.put(key, larger, 384)
        cache.put(key, ImageBitmap(144, 72), 192)
        assertSame(larger, cache.get(key))
        assertEquals(384, cache.requested(key))
        assertNull(cache.get(key.copy(version=2)))
        assertNull(cache.get(key.copy(uri=Uri.parse("content://test/2"))))
        cache.put(key, larger, 640)
        assertEquals(640, cache.requested(key))
    }

    private fun ownMedia(movie: Boolean, use: (MediaTile) -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val resolver = app.contentResolver
        val name = "Pocket-test-" + UUID.randomUUID() + if (movie) ".mp4" else ".png"
        val uri = checkNotNull(resolver.insert(if (movie) PhoneMedia.movies else PhoneMedia.pictures,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, if (movie) "video/mp4" else "image/png")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out ->
                if (movie) runner.context.assets.open("portrait-test.mp4").use { it.copyTo(out) }
                else {
                    val image = Bitmap.createBitmap(1330, 870, Bitmap.Config.ARGB_8888)
                    image.eraseColor(0xff5175b3.toInt())
                    assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, out))
                    image.recycle()
                }
            }
            val entry = MediaEntry(token(), name, if (movie) "video" else "photo", 1024, System.currentTimeMillis(), 1)
            use(MediaTile(entry, local=uri))
        } finally { resolver.delete(uri, null, null) }
    }

    @Test fun directPhoneAndSavedPostersAreBounded() {
        ownMedia(true) { tile ->
            runBlocking {
                val start = SystemClock.elapsedRealtimeNanos()
                val poster = checkNotNull(app.galleryBitmap(tile.copy(local=null, saved=tile.local), 288))
                report("Movie poster us=" + (SystemClock.elapsedRealtimeNanos()-start)/1000)
                assertTrue(poster.width in 1..288 && poster.height in 1..288)
                assertNull(app.galleryBitmap(tile.copy(local=null), 288))
            }
        }
    }

    @Test fun aWarmTileOpensThePictureWithoutAnExternalViewer() {
        ownMedia(false) { tile ->
            val cache = GalleryThumbnails()
            val key = GalleryThumbnails.Key(tile.item.id, tile.item.seq, null, tile.local, false, 0)
            val start = SystemClock.elapsedRealtimeNanos()
            val photo = checkNotNull(runBlocking { app.galleryBitmap(tile, 384) })
            report("Phone grid photo us=" + (SystemClock.elapsedRealtimeNanos()-start)/1000)
            assertTrue(photo.width in 1..384 && photo.height in 1 until photo.width)
            cache.put(key, photo, 384)
            val sync = SiftSync.get(app)
            val pressed = AtomicLong()
            val firstPicture = AtomicLong()
            var shown by mutableStateOf<OpenPhotos?>(null)
            compose.setContent {
                PocketTheme(dark=true) {
                    CompositionLocalProvider(LocalGalleryThumbnails provides cache) {
                        PhotoTile(tile, sync, Modifier.size(120.dp), edge=384) {
                            firstPicture.set(0)
                            pressed.set(SystemClock.elapsedRealtimeNanos())
                            shown = OpenPhotos(listOf(tile), 0, 1, 0, false)
                        }
                        shown?.let {
                            PhotoViewer(it, sync, { shown=null }, { error("Unexpected external viewer") },
                                Modifier.drawWithContent {
                                    drawContent()
                                    firstPicture.compareAndSet(0, SystemClock.elapsedRealtimeNanos())
                                })
                        }
                    }
                }
            }
            val label = tile.item.name
            val times = if (InstrumentationRegistry.getArguments().getString("measureGallery")=="true") 6 else 1
            repeat(times) { pass ->
                compose.onNodeWithContentDescription(label, substring=true).performClick()
                compose.onNodeWithContentDescription(label).assertIsDisplayed()
                val micros = (SystemClock.elapsedRealtimeNanos()-pressed.get())/1000
                val drawing = (firstPicture.get()-pressed.get())/1000
                assertTrue("Picture not drawn", drawing>0)
                report("Tap to first picture draw pass=$pass us=$drawing idleAssertionUs=$micros")
                compose.onNodeWithContentDescription("Close photo").performClick()
                compose.runOnIdle { assertNull(shown) }
            }
        }
    }
}
