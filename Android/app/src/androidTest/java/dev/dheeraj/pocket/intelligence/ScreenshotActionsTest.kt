package dev.dheeraj.pocket.intelligence

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotActionsTest {
    @get:Rule val compose = createComposeRule()
    private val events = mutableListOf<String>()

    private fun show(text: String) {
        val suggestions = ScreenshotInsights.suggest(text)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ScreenshotActionRow(suggestions,
                        onDownload = { events.add("download $it") },
                        onReadText = { events.add("reader") },
                        open = { events.add("open $it") },
                        copy = { events.add("copy $it") }
                    )
                }
            }
        }
        compose.waitForIdle()
        assertTrue(events.isEmpty())
    }

    @Test fun noExternalActionBeforeExplicitTapAndEachButtonHasOneDestination() {
        val url = "https://media.example.org/travel.mp4"
        show(url)
        for (label in listOf("Download media", "Open link", "Copy link", "Read text")) {
            compose.onNodeWithText(label).performScrollTo().performClick()
        }
        assertEquals(listOf("download $url", "open $url", "copy $url", "reader"), events)
    }

    @Test fun secretsDoNotAppearInLabelsAndOnlyCopyOnRequest() {
        show("Your verification code is 007512")
        compose.onNodeWithText("007512", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open link").assertDoesNotExist()
        compose.onNodeWithText("Copy code").performClick()
        assertEquals(listOf("copy 007512"), events)
    }

    @Test fun nothingDetectedAddsNoControls() {
        show("")
        ScreenshotVerb.entries.forEach { compose.onNodeWithText(it.label).assertDoesNotExist() }
    }
}
