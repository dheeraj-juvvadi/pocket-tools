package dev.dheeraj.pocket.intelligence

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.TextSnippet
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Suggestions for the selected image only. No persisted OCR, clipboard reads or URL previews. */
@Composable
fun ScreenshotActions(
    uri: Uri,
    onDownload: (String) -> Unit,
    onReadText: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var actions by remember(uri) { mutableStateOf(emptyList<ScreenshotSuggestion>()) }
    LaunchedEffect(uri) {
        actions = ScreenshotReader.read(context.applicationContext, uri)
    }
    key(uri) {
        ScreenshotActionRow(actions, onDownload, onReadText, context::openWebLink, context::copyValue, modifier)
    }
}

@Composable
internal fun ScreenshotActionRow(
    actions: List<ScreenshotSuggestion>,
    onDownload: (String) -> Unit,
    onReadText: () -> Unit,
    open: (String) -> Unit,
    copy: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (actions.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        actions.forEachIndexed { index, action ->
            val icon = when (action.verb) {
                ScreenshotVerb.Download -> Icons.Outlined.Download
                ScreenshotVerb.Open -> Icons.AutoMirrored.Outlined.OpenInNew
                ScreenshotVerb.Read -> Icons.AutoMirrored.Outlined.TextSnippet
                else -> Icons.Outlined.ContentCopy
            }
            val leading = index == 0 && action.verb != ScreenshotVerb.Read
            val ink = if (leading) colors.onPrimaryContainer else colors.onSurface
            val sameLink = action.verb == ScreenshotVerb.Open && index > 0 && actions[index - 1].value == action.value
            Row(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .background(if (leading) colors.primaryContainer else colors.surfaceContainer)
                    .clickable(role = Role.Button) {
                        when (action.verb) {
                            ScreenshotVerb.Download -> onDownload(action.value)
                            ScreenshotVerb.Open -> open(action.value)
                            ScreenshotVerb.Read -> onReadText()
                            else -> copy(action.value)
                        }
                    }
                    .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(icon, null, Modifier.size(19.dp), tint = if (leading) colors.primary else ink)
                Column {
                    Text(action.verb.label, style = type.labelMedium, color = ink, fontWeight = FontWeight.SemiBold)
                    action.detail?.takeUnless { sameLink }?.let { detail ->
                        val isHost = action.verb == ScreenshotVerb.Open || action.verb == ScreenshotVerb.Download
                        Text(
                            detail, Modifier.widthIn(max = 178.dp), style = type.bodySmall, maxLines = 1,
                            color = if (leading) colors.onPrimaryContainer.copy(alpha = .81f) else colors.onSurfaceVariant,
                            overflow = if (isHost) TextOverflow.StartEllipsis else TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

internal fun Context.openWebLink(value: String) {
    val target = Uri.parse(value)
    if (target.scheme !in setOf("http", "https") || target.host.isNullOrEmpty() || target.userInfo != null) return
    val intent = Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "No browser available. You can still copy the link.", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "Couldn’t open this link.", Toast.LENGTH_SHORT).show()
    }
}

internal fun Context.copyValue(value: String) {
    val clip = ClipData.newPlainText("Pocket", value)
    // The screenshot can contain a private code. Suppress system clipboard previews on supported devices.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    try {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "Clipboard access unavailable.", Toast.LENGTH_SHORT).show()
    }
}
