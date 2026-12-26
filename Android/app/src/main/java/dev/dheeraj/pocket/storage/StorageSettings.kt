package dev.dheeraj.pocket.storage

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.FilePicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private const val MANUAL_REVIEW = "Open Pictures/Sift in Files to review other copies. Check that you still have the originals first."

@Composable
internal fun StorageSettings(
    limit: Int, change: (Int) -> Unit, paired: Boolean, onTrashed: (Set<Uri>) -> Unit,
) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    var review by remember { mutableStateOf(false) }
    val usage by produceState<SpaceUsage?>(null, context) {
        value = withContext(Dispatchers.IO) { runCatching { PocketSpace.budget(context).collect() }.getOrNull() }
    }
    HorizontalDivider(color = c.outlineVariant)
    ScreenshotLimit(limit, change)
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Storage, null, tint = c.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text("Temporary storage", style = t.titleSmall)
            val used = usage?.let { Formatter.formatShortFileSize(context, it.managed) + " used · " }.orEmpty()
            Text(used + "3 GB budget including search", style = t.bodySmall, color = c.onSurfaceVariant)
        }
    }
    if (paired) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { review = true }
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.PhotoLibrary, null, tint = c.onSurfaceVariant)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("Review older copies", style = t.titleSmall)
                Text("Pictures/Sift on this phone", style = t.bodySmall, color = c.onSurfaceVariant)
            }
            Icon(Icons.Outlined.ChevronRight, null, tint = c.outline)
        }
        if (review) {
            if (Build.VERSION.SDK_INT >= 30) CopyReview(onTrashed) { review = false }
            else AlertDialog(onDismissRequest = { review = false }, title = { Text("Review in Files") },
                text = { Text("Android 11 or later is required for system Trash. " + MANUAL_REVIEW) },
                confirmButton = { TextButton({ review = false }) { Text("Close") } })
        }
    }
}

@Composable
internal fun ScreenshotLimit(limit: Int, change: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button) { menu = true }
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Image, null, tint = c.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text("Mac screenshots", style = t.titleSmall)
            Text("Recent previews in Pocket", style = t.bodySmall, color = c.onSurfaceVariant)
        }
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (limit == 0) "Off" else limit.toString(), style = t.titleSmall, color = c.primary)
                Icon(Icons.Outlined.ArrowDropDown, null, tint = c.primary)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (number in listOf(0, 10, 25, 50, 100)) {
                    DropdownMenuItem(text = { Text(if (number == 0) "Off (0)" else number.toString()) },
                        trailingIcon = { if (limit == number) Icon(Icons.Outlined.Check, "Selected", tint = c.primary) },
                        onClick = {
                            menu = false
                            if (number != limit) {
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                change(number)
                            }
                        })
                }
            }
        }
    }
}

@RequiresApi(30)
@Composable
private fun CopyReview(onTrashed: (Set<Uri>) -> Unit, dismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    var inspector by remember { mutableStateOf<LegacyCopies?>(null) }
    var items by remember { mutableStateOf<List<VerifiedCopy>>(emptyList()) }
    var selected by remember { mutableStateOf(emptySet<Uri>()) }
    var checking by remember { mutableStateOf(true) }
    var progress by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        checking = false
        if (it.resultCode == Activity.RESULT_OK) {
            onTrashed(selected)
            items = items.filterNot { copy -> copy.uri in selected }
            selected = emptySet()
            if (items.isEmpty()) dismiss()
        } else if (it.data?.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true) {
            message = "Android couldn’t open Trash. " + MANUAL_REVIEW
        }
    }
    LaunchedEffect(app) {
        try {
            val source = withContext(Dispatchers.IO) { LegacyCopies(app) }
            inspector = source
            items = withContext(Dispatchers.IO) {
                source.review { checked, total ->
                    if (total > 10) progress = "Checked $checked of $total copies"
                }
            }
            if (items.isEmpty()) message = "No unchanged automatic copies could be verified. " + MANUAL_REVIEW
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { message = "Couldn’t verify these copies. " + MANUAL_REVIEW }
        finally { checking = false }
    }
    fun confirm() {
        if (checking || selected.isEmpty()) return
        val source = inspector ?: return
        val chosen = items.filter { it.uri in selected }
        checking = true
        scope.launch {
            try {
                val sender = withContext(Dispatchers.IO) { source.request(chosen) }
                check(source.stillPaired())
                request.launch(IntentSenderRequest.Builder(sender).build())
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                checking = false
                message = "Couldn’t verify the selection again. Reopen the review to refresh it. " + MANUAL_REVIEW
            }
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Older Mac screenshots") },
        text = {
            when {
                checking -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (items.isEmpty()) progress ?: "Checking copies in Pictures/Sift…" else "Checking selected copies…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                message != null -> Text(message.orEmpty())
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    item {
                        Text("Choose up to 100 phone copies. Android will ask before moving them to Trash. Mac files stay untouched.",
                            style = t.bodyMedium, modifier = Modifier.padding(bottom = 12.dp))
                    }
                    items(items, key = { it.uri.toString() }) { copy ->
                        val marked = copy.uri in selected
                        val info = copy.receipt
                        val file = PocketFile(copy.uri, info.name, info.mime, info.copied)
                        Row(Modifier.fillMaxWidth().toggleable(value = marked, role = Role.Checkbox,
                            enabled = marked || selected.size < LegacyCopies.MAX_SELECTION, onValueChange = {
                                selected = if (it) selected + copy.uri else selected - copy.uri
                            }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilePicture(file, Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)))
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(info.name.removePrefix("Screenshot Sift "), style = t.labelLarge,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(info.copied))
                                Text(date + " · " + Formatter.formatShortFileSize(app, copy.bytes),
                                    style = t.bodySmall, color = c.onSurfaceVariant)
                            }
                            Checkbox(checked = marked, onCheckedChange = null)
                        }
                    }
                    item { Text(MANUAL_REVIEW, style = t.bodySmall, color = c.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp)) }
                }
            }
        },
        confirmButton = {
            if (message == null && !checking) TextButton(onClick = ::confirm, enabled = selected.isNotEmpty()) {
                Text(if (selected.isEmpty()) "Move to Trash" else "Move ${selected.size} to Trash")
            }
        },
        dismissButton = { TextButton(dismiss) { Text(if (checking) "Cancel" else "Close") } })
}
