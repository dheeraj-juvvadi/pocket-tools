package dev.dheeraj.pocket.storage

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dheeraj.pocket.sync.SyncState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotLimitAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun defaultAndAllPreviewCountsCanBeSelected() {
        val current = mutableIntStateOf(SyncState().screenshotLimit)
        val events = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                ScreenshotLimit(current.intValue) {
                    current.intValue = it
                    events += it
                }
            }
        }
        compose.onNodeWithText("25").assertExists()
        val choices = listOf(0, 10, 50, 100, 25)
        for (number in choices) {
            compose.onNodeWithText("Mac screenshots").performClick()
            compose.onNodeWithText(if (number == 0) "Off (0)" else number.toString()).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(if (number == 0) "Off" else number.toString()).assertExists()
        }
        assertEquals(choices, events)
    }
}
