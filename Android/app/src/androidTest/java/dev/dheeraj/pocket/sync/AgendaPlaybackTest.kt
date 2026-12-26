package dev.dheeraj.pocket.sync

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.PocketStore
import dev.dheeraj.pocket.ui.HomeTabs
import dev.dheeraj.pocket.ui.PocketTheme
import dev.dheeraj.pocket.ui.ViewerActivity
import dev.dheeraj.pocket.ui.viewerIntent
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgendaPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val runner=InstrumentationRegistry.getInstrumentation()
    private val app=runner.targetContext
    private val inspect get()=InstrumentationRegistry.getArguments().getString("inspectAgenda")
    private val now=LocalDate.now()
    private fun example(index: Int,day: LocalDate?,kind: FileKind,title: String): ReadyCard {
        val source=if (index%2==1) "Gmail" else "WhatsApp"
        return ReadyCard(index.toString().padStart(64,'a'),title,"Studio",listOf(source),
            "Send a copy of the requested document.",day?.toString().orEmpty(),"","none",
            listOf(ReadyNeed(kind,listOf(if (kind==FileKind.Photo) "jpg" else "pdf"),
                if (kind==FileKind.Photo) 25000 else 0)),System.currentTimeMillis()/1000,
            dueDate=day?.toString().orEmpty())
    }
    private fun cards(): List<ReadyCard> {
        val month=YearMonth.from(now)
        return listOf(example(1,month.atDay(27),FileKind.Photo,"Campus ID photo"),
            example(2,month.atDay(28),FileKind.Resume,"Internship application"),
            example(3,month.atDay(28),FileKind.Certificate,"Portfolio review"),
            example(4,month.atDay(23),FileKind.Signature,"Course registration"),
            example(5,month.plusMonths(1).atDay(4),FileKind.Transcript,"Exchange programme"),
            example(6,null,FileKind.Document,"Studio files"))
    }

    @Test fun calendarRollsAcrossTheYearAndKeepsUndatedRequests() {
        val view=ReadyView(items=cards(),paired=true,available=true,sources=listOf("Gmail","WhatsApp"),
            updated=System.currentTimeMillis()/1000,checked=System.currentTimeMillis()/1000)
        compose.setContent {
            PocketTheme(dark=inspect!="light") {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Column {
                        Box(Modifier.weight(1f)) {
                            ReadyBoard(viewModel<PocketStore>(),{},{},view,SyncState(anywhere=true))
                        }
                        HomeTabs(0,view.items.size) {}
                    }
                }
            }
        }
        val month=YearMonth.from(now)
        fun shown(m:YearMonth) = compose.onNodeWithText(m.month.getDisplayName(TextStyle.FULL,Locale.ENGLISH))
        shown(month).assertIsDisplayed()
        compose.onNodeWithContentDescription("4 Due this month").assertExists()
        if (inspect!=null) {
            // Opt-in preview of the same surface tested here, for interactive device review.
            compose.waitUntil(180000) { compose.onAllNodesWithText("Ready").fetchSemanticsNodes().isEmpty() ||
                compose.onAllNodesWithText("By date").fetchSemanticsNodes().isNotEmpty() }
            return
        }
        compose.onNodeWithContentDescription("Next month").performClick()
        compose.waitForIdle()
        shown(month.plusMonths(1)).assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous month").performClick()
        compose.waitForIdle()
        shown(month).assertIsDisplayed()
        compose.onNodeWithContentDescription("2 requests due",substring=true).performClick()
        compose.onNodeWithText("Show all").assertIsDisplayed().performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Studio files"))
        compose.onNodeWithText("Studio files").assertIsDisplayed()
    }

    @Test fun readyMenuExplainsTheCloudScheduleAndShowsTheNextCheck() {
        val nowSeconds=System.currentTimeMillis()/1000
        val view=ReadyView(items=cards(),paired=true,available=true,sources=listOf("Gmail","WhatsApp"),
            updated=nowSeconds,checked=nowSeconds,nextCheck=nowSeconds+18_000L)
        compose.setContent {
            PocketTheme(dark=inspect!="light") {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    ReadyBoard(viewModel<PocketStore>(),{},{},view,SyncState(anywhere=true))
                }
            }
        }
        compose.onNodeWithContentDescription("Request options").performClick()
        compose.onNodeWithText("Sonnet 5.6 · Every 5 hours").assertIsDisplayed()
        compose.onNodeWithText("Next check ",substring=true).assertIsDisplayed()
        if (inspect=="schedule") {
            compose.waitUntil(120000) {
                compose.onAllNodesWithText("Sonnet 5.6 · Every 5 hours").fetchSemanticsNodes().isEmpty()
            }
        }
    }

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
