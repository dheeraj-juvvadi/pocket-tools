package dev.dheeraj.pocket.photo

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.dheeraj.pocket.fit.FitDraft
import dev.dheeraj.pocket.fit.LimitChooser
import dev.dheeraj.pocket.fit.displayBytes
import dev.dheeraj.pocket.fit.exactBytes


@Composable
internal fun ExportStatus(editor: PhotoSession, progress: Float) {
    val phase = when {
        progress < .32f -> "Reading original"
        progress < .84f -> "Applying edits"
        progress < .96f && editor.options.limit != null -> "Fitting to size"
        progress < .96f -> "Encoding ${editor.options.format.label}"
        else -> "Saving copy"
    }
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    EditedThumbnail(editor, 62.dp)
                    Column(Modifier.weight(1f)) {
                        Text(phase, style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        editor.outputSize?.let {
                            val options = editor.options
                            val detail = if (options.limit == null) "${options.size(it).label} px"
                                else "Under ${options.draft().capLabel}"
                            Text(detail, style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExportPhotoSheet(editor: PhotoSession, onDismiss: () -> Unit, onCreate: () -> Unit) {
    val full = editor.outputSize ?: return
    val options = editor.options
    val touch = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    var limitText by rememberSaveable { mutableStateOf(options.draft().limit) }
    var useMB by rememberSaveable { mutableStateOf(options.mb) }
    val draft = FitDraft(limitText, useMB)
    val fitting = options.limit != null
    val problem = if (fitting) draft.problem else null
    val maximum = options.copy(longest = Int.MAX_VALUE, kb = null).size(full)
    val colors = MaterialTheme.colorScheme
    val sizes = listOf(Int.MAX_VALUE, 4096, 2048, 1080, 720).filter { it == Int.MAX_VALUE || it < maximum.longest }
    val selected = options.longest.takeIf { it in sizes } ?: Int.MAX_VALUE
    val result = options.size(full)
    ModalBottomSheet(
        onDismissRequest = onDismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                EditedThumbnail(editor, 72.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Export a copy", style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.semantics { heading() })
                    val detail = when {
                        !fitting -> result.label + " px"
                        problem == null -> "Under ${draft.capLabel}"
                        else -> "Choose a file limit"
                    }
                    Text(detail, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                    if (!fitting && maximum != full) Text("Limited to ${maximum.label} on this phone.",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(
                Modifier.padding(horizontal = 20.dp).fillMaxWidth()
                    .background(colors.surfaceContainer, RoundedCornerShape(18.dp))
                    .padding(4.dp).selectableGroup()
            ) {
                PhotoFormat.entries.forEach { format ->
                    val selectedFormat = format == options.format
                    Box(
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                            .background(if (selectedFormat) colors.surface else colors.surfaceContainer)
                            .selectable(selectedFormat, role = Role.RadioButton) {
                                if (!selectedFormat) {
                                    focus.clearFocus()
                                    touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                    editor.options = options.copy(format = format)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(format.label, color = if (selectedFormat) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                    }
                }
            }
            if (options.format == PhotoFormat.Jpeg) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp))
                            .toggleable(fitting, role = Role.Switch) { enabled ->
                                focus.clearFocus()
                                touch.performHapticFeedback(
                                    if (enabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff
                                )
                                editor.options = options.copy(kb = if (enabled) draft.kb ?: 100 else null, mb = useMB)
                            }.heightIn(min = 62.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Fit to file size", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(fitting, onCheckedChange = null)
                    }
                    if (fitting) {
                        Spacer(Modifier.height(6.dp))
                        LimitChooser(draft, enabled = true) { value, _ ->
                            limitText = value.limit
                            useMB = value.mb
                            value.kb?.let { editor.options = options.copy(kb = it, mb = value.mb) }
                        }
                        if (problem != null) {
                            Text(problem, Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodyMedium, color = colors.error)
                        }
                    }
                }
            }
            if (!fitting && sizes.size > 1) {
                Spacer(Modifier.height(16.dp))
                Column(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 8.dp)) {
                    for (longest in sizes) {
                        val dimensions = options.copy(longest = longest).size(full)
                        val label = when {
                            longest != Int.MAX_VALUE -> "$longest px"
                            maximum == full -> "Original size"
                            else -> "Maximum"
                        }
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                                .selectable(longest == selected, role = Role.RadioButton) {
                                    if (longest != selected) touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                    editor.options = options.copy(longest = longest)
                                }.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = longest == selected, onClick = null)
                            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Text(dimensions.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.End, color = colors.onSurfaceVariant)
                        }
                    }
                }
            }
            if (!fitting && options.format != PhotoFormat.Png) {
                Text("Quality", Modifier.padding(start = 20.dp, top = 14.dp), style = MaterialTheme.typography.titleMedium)
                PhotoRuler("Quality", options.quality, "${options.quality}%", 20, 100, 94, 1,
                    onChange = { q, _ -> editor.options = options.copy(quality = q) }, onFinish = {}, quality = true)
            }
            val note = when (options.format) {
                PhotoFormat.Png -> "Lossless PNG keeps transparent areas."
                PhotoFormat.Jpeg -> if (fitting) "Resolution and quality adjust to fit. Your crop stays the same."
                    else "JPEG fills transparent areas with white."
                PhotoFormat.WebP -> "WebP keeps transparent areas."
            }
            Text("$note Location and camera details are removed.",
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            Button(
                onClick = onCreate, enabled = problem == null && !editor.busy, shape = RoundedCornerShape(50),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(min = 54.dp)
            ) { Text("Save copy", style = MaterialTheme.typography.titleMedium) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoResultSheet(editor: PhotoSession, copy: PhotoCopy, onDismiss: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    fun launch(share: Boolean) {
        try {
            val intent = if (share) Intent(Intent.ACTION_SEND).apply {
                type = copy.mime
                putExtra(Intent.EXTRA_STREAM, copy.uri)
                clipData = ClipData.newRawUri(copy.name, copy.uri)
            } else Intent(Intent.ACTION_VIEW).setDataAndType(copy.uri, copy.mime)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(if (share) Intent.createChooser(intent, "Share photo") else intent)
        } catch (_: Exception) {
            error = if (share) "Sharing isn’t available on this phone." else "No app can open this file."
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                EditedThumbnail(editor, 86.dp, modifier = Modifier.photoEntrance())
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Outlined.CheckCircle, null, tint = colors.primary)
                        Text("Copy saved", style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite; heading() })
                    }
                    Text(copy.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${copy.size.label} px   ·   ${displayBytes(copy.bytes)}",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    if (editor.options.limit != null) Text(exactBytes(copy.bytes),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                }
            }
            error?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = { launch(false) }, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open")
                }
                FilledTonalButton(onClick = { launch(true) }, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                    Icon(Icons.Outlined.Share, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Share")
                }
            }
            dev.dheeraj.pocket.ui.NextFileButton(copy.uri)
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Done") }
        }
    }
}

@Composable
internal fun SavePresetDialog(editor: PhotoSession, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val exists = editor.presets.any { it.name.equals(name.trim(), true) }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Save preset", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    EditedThumbnail(editor, 58.dp)
                    Text(editor.recipe.grade.summary(), style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(name, { name = it.take(32) }, label = { Text("Preset name") }, singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    supportingText = { Text(if (exists) "That name is taken." else "Excludes crop and rotation.") },
                    isError = exists)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && !exists,
                onClick = { editor.savePreset(name); onDismiss() }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetSheet(editor: PhotoSession, onDismiss: () -> Unit) {
    var remove by rememberSaveable { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        Text("My presets", Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            style = MaterialTheme.typography.headlineMedium)
        LazyColumn(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(editor.presets, key = { it.name }) { item ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
                        .background(colors.surfaceContainer)
                        .clickable(role = Role.Button, onClickLabel = "Apply ${item.name}") {
                            editor.grade(item.grade)
                            editor.select(PhotoTool.Light)
                            onDismiss()
                        }.padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    EditedThumbnail(editor, 64.dp, editor.recipe.copy(grade = item.grade))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        Text(item.grade.summary(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    IconButton(onClick = { remove = item.name }) {
                        Icon(Icons.Outlined.DeleteOutline, "Delete ${item.name}")
                    }
                }
            }
        }
    }
    remove?.let { name ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Delete “$name”?") },
            confirmButton = {
                TextButton(onClick = {
                    editor.presets.firstOrNull { it.name == name }?.let(editor::removePreset)
                    remove = null
                    if (editor.presets.isEmpty()) onDismiss()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } }
        )
    }
}
