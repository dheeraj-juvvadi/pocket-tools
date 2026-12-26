package dev.dheeraj.pocket.scan

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.dheeraj.pocket.ui.PocketArt
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanSheet(
    title: String, close: () -> Unit, saved: Boolean = false, content: @Composable ColumnScope.() -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 12.dp).size(38.dp, 4.dp)
                .background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
        }
    ) {
        Column(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxWidth()
                .imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp).padding(bottom = 24.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f).semantics { heading() }
                )
                if (saved) TextButton(onClick = close) { Text("Done") }
                else IconButton(onClick = close) {
                    Box(Modifier.size(34.dp).background(MaterialTheme.colorScheme.surfaceContainer, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Close, "Close", Modifier.size(18.dp))
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
internal fun AddPageSheet(actions: CaptureActions, close: () -> Unit) {
    ScanSheet("Add pages", close) { CaptureButtons(actions) }
}

@Composable
internal fun ExportSheet(
    settings: PdfOptions, store: ScanStorage, pages: List<ScanPage>,
    close: () -> Unit, submit: (PdfOptions) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(settings.name.removeSuffix(".pdf")) }
    var compact by rememberSaveable { mutableStateOf(settings.compact) }
    var searchable by rememberSaveable { mutableStateOf(settings.searchable) }
    var paper by rememberSaveable { mutableStateOf(settings.size) }
    val colors = MaterialTheme.colorScheme
    ScanSheet("Save PDF", close) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PageStack(store, pages, Modifier.size(66.dp, 78.dp))
            Spacer(Modifier.width(14.dp))
            OutlinedTextField(
                value = name, onValueChange = { name = it.take(100) }, label = { Text("File name") },
                suffix = { if (!name.endsWith(".pdf", ignoreCase = true)) Text(".pdf") },
                singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                shape = RoundedCornerShape(16.dp), modifier = Modifier.weight(1f),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = colors.outlineVariant, unfocusedContainerColor = colors.surfaceContainer
                )
            )
        }
        Spacer(Modifier.height(18.dp))
        Text("Page size", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceContainer).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            PaperSize.entries.forEach { size ->
                val selected = size == paper
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                        .background(if (selected) colors.primary else colors.surfaceContainer)
                        .selectable(selected, role = Role.RadioButton) { paper = size }
                        .heightIn(min = 48.dp).padding(vertical = 8.dp, horizontal = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        size.label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                        color = if (selected) colors.onPrimary else colors.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Preference("Compact file", "Limit the long edge to 1,400 px", compact) { compact = it }
        Preference(
            "Searchable text", if (dev.dheeraj.pocket.BuildConfig.FLAVOR == "full") "Latin script · Works offline"
                else "Latin script · First use may need internet", searchable
        ) { searchable = it }
        Spacer(Modifier.height(20.dp))
        val count = if (pages.size == 1) "1 page" else "${pages.size} pages"
        ScanButton(
            "Save PDF · $count", Icons.Outlined.FileDownload,
            { submit(PdfOptions(name, paper, compact, searchable)) },
            Modifier.fillMaxWidth(), primary = true, enabled = name.trim(' ', '.').isNotEmpty()
        )
    }
}

@Composable
private fun Preference(label: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 64.dp).padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(3.dp))
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun TextResultSheet(result: String, pageNumber: Int, close: () -> Unit, share: () -> Unit) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1600); copied = false } }
    ScanSheet("Text on page $pageNumber", close) {
        SelectionContainer(
            Modifier.fillMaxWidth().heightIn(max = 360.dp).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .verticalScroll(rememberScrollState()).padding(18.dp)
        ) { Text(result, style = MaterialTheme.typography.bodyLarge) }
        Spacer(Modifier.height(22.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ScanButton("Share", Icons.Outlined.Share, share, Modifier.weight(1f))
            ScanButton(
                if (copied) "Copied" else "Copy text", if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                onClick = {
                    copied = runCatching {
                        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        clipboard.setPrimaryClip(ClipData.newPlainText("Page text", result))
                    }.isSuccess
                    if (!copied) Toast.makeText(context, "Couldn’t copy text", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f), primary = true
            )
        }
    }
}

@Composable
internal fun SavedSheet(
    result: ExportedScan, store: ScanStorage, pages: List<ScanPage>,
    close: () -> Unit, open: () -> Unit, share: () -> Unit
) {
    val context = LocalContext.current
    val count = if (result.pages == 1) "1 page" else "${result.pages} pages"
    ScanSheet("PDF saved", close, saved = true) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(158.dp, 146.dp)) {
            PageStack(store, pages, Modifier.matchParentSize())
            Box(
                Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 5.dp)
                    .scanEntrance(delayMs = 70, tilt = -10f).size(38.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape).padding(3.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Outlined.Check, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onPrimary)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            result.title, style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
        )
        Text(
            "$count · ${Formatter.formatShortFileSize(context, result.bytes)}",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 5.dp)
        )
        Spacer(Modifier.height(24.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ScanButton("Open", Icons.AutoMirrored.Outlined.OpenInNew, open, Modifier.weight(1f))
            ScanButton("Share", Icons.Outlined.Share, share, Modifier.weight(1f), primary = true)
        }
        dev.dheeraj.pocket.ui.NextFileButton(android.net.Uri.parse(result.uri))
    }
}

@Composable
internal fun ScanProgress(work: ScanWork, cancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = { if (work.cancellable) cancel() }) {
        Surface(
            modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
            shape = RoundedCornerShape(30.dp), color = colors.surface
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (work.count > 1) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            work.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            "${work.index} / ${work.count}", style = MaterialTheme.typography.labelLarge,
                            color = colors.onSurfaceVariant, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    val complete = (work.index - 1f).coerceAtLeast(0f) / work.count
                    val fill by animateFloatAsState(complete, tween(140, easing = ScanEase), label = "Pages complete")
                    Box(
                        Modifier.fillMaxWidth().height(5.dp).progressSemantics(complete)
                            .background(colors.outlineVariant, CircleShape).clip(CircleShape)
                    ) {
                        Box(Modifier.fillMaxWidth().height(5.dp).graphicsLayer {
                            translationX = -size.width * (1f - fill)
                        }.background(colors.primary, CircleShape))
                    }
                } else {
                    Box(Modifier.size(92.dp), contentAlignment = Alignment.Center) {
                        PocketArt("scan", Modifier.size(66.dp))
                        CircularProgressIndicator(Modifier.size(84.dp), strokeWidth = 2.dp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        work.label, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
                if (work.cancellable) {
                    TextButton(onClick = cancel, modifier = Modifier.padding(top = 12.dp)) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
internal fun ScanConfirm(
    title: String, body: String, confirm: String, cancel: String,
    onConfirm: () -> Unit, onDismiss: () -> Unit, destructive: Boolean = false
) {
    AlertDialog(
        onDismissRequest = onDismiss, shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = { Text(body, style = MaterialTheme.typography.bodyLarge) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(cancel) } }
    )
}

@Composable
internal fun ScanNotice(message: String, close: () -> Unit) {
    val title = message.substringBefore(". ")
    val detail = message.substringAfter(". ", "")
    AlertDialog(
        onDismissRequest = close, shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = if (detail.isEmpty()) null else {
            { Text(detail, style = MaterialTheme.typography.bodyLarge) }
        },
        confirmButton = { TextButton(onClick = close) { Text("OK") } }
    )
}
