package dev.dheeraj.pocket.sync

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.PocketTheme
import dev.dheeraj.pocket.ui.ViewerActivity
import dev.dheeraj.pocket.ui.viewerIntent
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalleryVideoAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val runner=InstrumentationRegistry.getInstrumentation()
    private val app=runner.targetContext

    @Test fun localVideoUsesTheSamePlayerAsTheGallery() {
        assumeTrue(Build.VERSION.SDK_INT>=29)
        val resolver=app.contentResolver
        val uri=checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,"Pocket-"+UUID.randomUUID()+".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try {
            runner.context.assets.open("portrait-test.mp4").use { input ->
                checkNotNull(resolver.openOutputStream(uri)).use { input.copyTo(it) }
            }
            val sample=PocketFile(uri,"Clip.mp4","video/mp4",System.currentTimeMillis())
            val intent=app.viewerIntent(sample)
            assertEquals(ViewerActivity::class.java.name,intent.component?.className)
            assertEquals(uri,intent.data)
            val entry=MediaEntry(token(),"Clip.mp4","video",200000,System.currentTimeMillis(),1)
            val list=OpenPhotos(listOf(MediaTile(entry,local=uri)),0,1,0,false)
            var closed=false
            compose.setContent {
                PocketTheme(dark=true) {
                    PhotoViewer(list,SiftSync.get(app),{ closed=true },{ error("Unexpected external viewer") })
                }
            }
            compose.waitUntil(15000) {
                compose.onAllNodesWithContentDescription("Video playing").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("Pause").performClick()
            compose.onNodeWithContentDescription("Video paused").assertExists()
            compose.onNodeWithContentDescription("Video position").assertExists()
            val mute=if (compose.onAllNodesWithContentDescription("Mute").fetchSemanticsNodes().isEmpty()) "Unmute" else "Mute"
            compose.onNodeWithContentDescription(mute).performClick()
            compose.onNodeWithContentDescription(if (mute=="Mute") "Unmute" else "Mute").assertExists()
            compose.onNodeWithContentDescription("Close video").performClick()
            compose.runOnIdle { assertTrue(closed) }
        } finally { resolver.delete(uri,null,null) }
    }
}
