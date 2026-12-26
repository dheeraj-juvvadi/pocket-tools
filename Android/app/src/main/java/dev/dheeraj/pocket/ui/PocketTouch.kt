package dev.dheeraj.pocket.ui

import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView

/** Android's view feedback follows the platform's vibration settings. No raw vibrator permission. */
private class PocketTouch(private val view: View, val enabled: () -> Boolean) : HapticFeedback {
    private var previousTick = -100L
    private var previousConfirmation = -500L
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        if (!enabled() || !view.hasWindowFocus()) return
        if (hapticFeedbackType == HapticFeedbackType.Confirm) {
            val now = SystemClock.elapsedRealtime()
            if (now - previousConfirmation < 400L) return
            previousConfirmation = now
        }
        val action = when (hapticFeedbackType) {
            HapticFeedbackType.Confirm -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
            HapticFeedbackType.Reject -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
            HapticFeedbackType.LongPress -> HapticFeedbackConstants.LONG_PRESS
            HapticFeedbackType.GestureEnd -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_END else HapticFeedbackConstants.VIRTUAL_KEY
            HapticFeedbackType.ToggleOn -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.VIRTUAL_KEY
            HapticFeedbackType.ToggleOff -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
            else -> {
                val now = SystemClock.elapsedRealtime()
                if (now - previousTick < 33L) return
                previousTick = now
                if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
            }
        }
        view.performHapticFeedback(action)
    }
}

@Composable
internal fun TouchFeedback(enabled: Boolean, content: @Composable () -> Unit) {
    val view = LocalView.current
    val current by rememberUpdatedState(enabled)
    val feedback = remember(view) { PocketTouch(view) { current } }
    CompositionLocalProvider(LocalHapticFeedback provides feedback, content = content)
}

internal val LocalNextAction = staticCompositionLocalOf<((Uri) -> Unit)?> { null }

@Composable
internal fun NextFileButton(uri: Uri) {
    val next = LocalNextAction.current ?: return
    TextButton(onClick = { next(uri) }, modifier = Modifier.fillMaxWidth()) {
        Text("Use in another tool")
    }
}
