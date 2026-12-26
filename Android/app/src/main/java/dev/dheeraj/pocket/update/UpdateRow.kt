package dev.dheeraj.pocket.update

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.BuildConfig

@Composable
internal fun UpdateRow(center: UpdateCenter) {
    if (!center.configured) return
    val ui by center.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val touch = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val latest = ui.latest
    val details = when (ui.phase) {
        UpdatePhase.Checking -> "Checking for updates…"
        UpdatePhase.Current -> "You’re up to date"
        UpdatePhase.Available -> "New version · " + latest?.version
        UpdatePhase.Downloading -> "Downloading · " + ui.progress + "%"
        UpdatePhase.Verifying -> "Verifying update…"
        UpdatePhase.Ready -> "Verified · " + latest?.version
        UpdatePhase.Saved -> "Saved and verified. Open the APK in Files to install."
        UpdatePhase.Unsupported -> "The latest version needs a different Android version or processor."
        UpdatePhase.Idle -> "Version " + BuildConfig.VERSION_NAME
    }
    var open by rememberSaveable { mutableStateOf(false) }
    var last by remember { mutableStateOf(ui.phase) }
    var exporting by rememberSaveable { mutableStateOf("") }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { uri ->
        if (uri != null) center.export(uri,exporting)
        exporting = ""
    }
    LaunchedEffect(ui.phase) {
        if (last == UpdatePhase.Verifying && ui.phase in setOf(UpdatePhase.Ready,UpdatePhase.Saved) && ui.problem == null)
            touch.performHapticFeedback(HapticFeedbackType.Confirm)
        last = ui.phase
    }
    Column(Modifier.padding(horizontal=20.dp).padding(top=10.dp,bottom=4.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min=64.dp),verticalAlignment=Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min=56.dp).clickable(role=Role.Button,onClickLabel="Update preferences") {
                open = !open
            },verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.SystemUpdate,null,Modifier.size(23.dp),tint=if (ui.pending) c.primary else c.onSurfaceVariant)
                Column(Modifier.padding(horizontal=12.dp)) {
                    Text("App updates",style=t.titleSmall)
                    Text(details,style=t.bodySmall,color=c.onSurfaceVariant,modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite })
                }
            }
            when (ui.phase) {
                UpdatePhase.Available -> FilledTonalButton(center::download) {
                    Text("Get " + Formatter.formatShortFileSize(context,latest?.bytes ?: 0L))
                }
                UpdatePhase.Downloading -> TextButton(center::cancel) { Text("Cancel") }
                UpdatePhase.Verifying, UpdatePhase.Checking -> CircularProgressIndicator(Modifier.padding(end=14.dp).size(20.dp),strokeWidth=2.dp)
                UpdatePhase.Saved, UpdatePhase.Ready -> Button({
                    if (latest != null) {
                        exporting = latest.fileName
                        save.launch("Pocket-" + latest.version + ".apk")
                    }
                }) {
                    Text(if (ui.phase == UpdatePhase.Saved) "Save again" else "Save APK")
                }
                else -> TextButton({ open = true; center.check() }) { Text("Check now") }
            }
        }
        if (ui.phase == UpdatePhase.Downloading)
            LinearProgressIndicator({ ui.progress / 100f },Modifier.fillMaxWidth().padding(bottom=10.dp))
        if (ui.problem != null) Text(ui.problem!!,style=t.bodySmall,color=c.error,modifier=Modifier.padding(bottom=8.dp))
        if (ui.pending && latest != null && !ui.busy)
            Text(latest.notes,style=t.bodyMedium,color=c.onSurfaceVariant,modifier=Modifier.padding(bottom=10.dp))
        AnimatedVisibility(open) {
            Row(Modifier.fillMaxWidth().heightIn(min=58.dp),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end=16.dp)) {
                    Text("Check daily",style=t.titleSmall)
                    Text("Only check when Pocket opens.",style=t.bodySmall,color=c.onSurfaceVariant)
                }
                Switch(ui.daily, { enabled ->
                    touch.performHapticFeedback(if (enabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                    center.daily(enabled)
                },modifier=Modifier.semantics { contentDescription = "Check daily" })
            }
        }
        HorizontalDivider(Modifier.padding(top=7.dp),color=c.outlineVariant)
    }
}
