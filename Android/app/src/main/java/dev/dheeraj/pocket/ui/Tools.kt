package dev.dheeraj.pocket.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.*
import dev.dheeraj.pocket.download.engine.DownloadEngine

@Composable
internal fun FilterStrip(items: List<String>, selected: String, select: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 19.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (value in items) {
            val on = value == selected
            Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).semantics { this.selected = on }
                .clickable(role = Role.Tab) {
                    if (!on) feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                    select(value)
                }, contentAlignment = Alignment.Center) {
                Text(value, style = MaterialTheme.typography.labelMedium,
                    color = if (on) c.background else c.onSurfaceVariant,
                    modifier = Modifier.background(if (on) c.onSurface else c.surfaceContainer,
                        RoundedCornerShape(14.dp)).padding(horizontal = if (items.size >= 5) 11.dp else 16.dp, vertical = 11.dp))
            }
        }
    }
}

@Composable
internal fun ActionLine(title: String, icon: ImageVector, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(11.dp))
        .clickable(role = Role.Button, onClick = action), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
internal fun ToolsScreen(store: PocketStore, back: () -> Unit, open: (ToolMatch) -> Unit) {
    val c = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    var search by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("All") }
    val tools = remember(search, category) { ToolSearch.find(search, category) }
    val listing = androidx.compose.foundation.lazy.rememberLazyListState()
    val hint = when (category) {
        "Documents" -> "Try “PDF under 1 MB”"
        "Video" -> "Try “Remove audio”"
        "QR codes" -> "Try “Scan a screenshot”"
        else -> "Try “Photo under 75 KB”"
    }
    Column(Modifier.fillMaxSize()) {
        Header("All tools", back) {
            Text(tools.size.toString(), color = c.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(end = 12.dp))
        }
        BasicTextField(search, { search = it.take(100) }, singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(c.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                focus.clearFocus()
                if (tools.size == 1) open(tools.first())
            }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
                .background(c.surfaceContainer, RoundedCornerShape(17.dp))
                .semantics { contentDescription = "Search tools" },
            decorationBox = { input ->
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Search, null, Modifier.padding(horizontal = 12.dp), tint = c.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                        if (search.isEmpty()) Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                        input()
                    }
                    if (search.isNotEmpty()) IconButton({ search = "" }) { Icon(Icons.Outlined.Close, "Clear") }
                    else Spacer(Modifier.width(12.dp))
                }
            })
        FilterStrip(listOf("All") + ToolCatalog.groups, category) { category = it }
        LaunchedEffect(search, category) { if (listing.firstVisibleItemIndex > 0) listing.scrollToItem(0) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listing,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)) {
            if (tools.isEmpty()) item {
                Text(if (category == "All") "No matching tools" else "No matches in $category",
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 22.dp))
                if (category != "All") TextButton({ category = "All" }) { Text("Search all tools") }
                else TextButton({ search = "" }) { Text("Clear search") }
            }
            val groups = if (search.isNotBlank()) listOf("Results") else ToolCatalog.groups
            for (group in groups) {
                val entries = if (search.isNotBlank()) tools else tools.filter { it.tool.group == group }
                if (entries.isEmpty()) continue
                item(key = group, contentType = "section") {
                    Text(group, style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(top = 14.dp, bottom = 7.dp))
                }
                items(entries, key = { it.tool.id }, contentType = { "tool" }) { match ->
                    ToolRow(match, store, open)
                }
                if (search.isBlank()) item { HorizontalDivider(Modifier.padding(top = 10.dp), color = c.outlineVariant) }
            }
        }
    }
}

@Composable
private fun ToolRow(match: ToolMatch, store: PocketStore, open: (ToolMatch) -> Unit) {
    val c = MaterialTheme.colorScheme
    val touch = androidx.compose.ui.platform.LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val tool = match.tool
    val setup = match.setup
    val shape = RoundedCornerShape(17.dp)
    Row(Modifier.fillMaxWidth().clip(shape)
        .then(if (setup != null) Modifier.background(c.surfaceContainer) else Modifier)
        .clickable(role = Role.Button) { focus.clearFocus(); open(match) }
        .heightIn(min = if (setup != null) 88.dp else 72.dp)
        .padding(start = if (setup != null) 10.dp else 0.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ToolPicture(store.art, tool.art, Modifier.size(if (setup != null) 60.dp else 46.dp))
        Column(Modifier.padding(start = 12.dp, end = 2.dp).weight(1f)) {
            Text(tool.title, style = MaterialTheme.typography.titleSmall)
            Text(setup?.summary ?: tool.summary, color = if (setup != null) c.primary else c.onSurfaceVariant,
                style = if (setup != null) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
                maxLines = if (setup != null) 3 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
        }
        if (setup != null) {
            Icon(Icons.Outlined.ArrowOutward, null, Modifier.padding(end = 16.dp).size(20.dp), tint = c.primary)
        } else {
            val pinned = tool.id in store.pinned
            IconButton({
                store.togglePin(tool.id)
                touch.performHapticFeedback(if (pinned) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff
                    else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
            }) {
                Icon(if (pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                    if (pinned) "Unpin " + tool.title else "Pin " + tool.title,
                    Modifier.size(18.dp), tint = if (pinned) c.primary else c.outline)
            }
        }
    }
}

@Composable
fun SettingsScreen(store: PocketStore, engine: DownloadEngine, back: () -> Unit, open: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    var confirm by rememberSaveable { mutableStateOf(false) }
    val qualities = listOf(0 to "Best", 2160 to "4K", 1080 to "1080p", 720 to "720p", 480 to "480p")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Header("Settings", back)
        dev.dheeraj.pocket.update.UpdateRow(store.updates)
        @Composable fun Label(title: String) =
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 5.dp))
        Label("Appearance")
        FilterStrip(Look.entries.map { it.name },store.look.name) { store.setTheme(Look.valueOf(it)) }
        Label("Sound and touch")
        Column(Modifier.padding(horizontal = 20.dp)) {
            val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
            Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).clip(RoundedCornerShape(14.dp))
                .clickable { open("voices") }, verticalAlignment = Alignment.CenterVertically) {
                PocketArt(store.sound.voice.art, Modifier.size(45.dp))
                Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
                    Text("Voices and pops", style = MaterialTheme.typography.titleSmall)
                    Text(if (store.sound.mode == Feedback.Voice) store.sound.voice.label else store.sound.mode.label,
                        color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                Icon(Icons.Outlined.ChevronRight, null, tint = c.outline)
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 62.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Haptics", style = MaterialTheme.typography.titleSmall)
                    Text("Feel each snap and save. Follows system vibration settings.", style = MaterialTheme.typography.bodySmall,
                        color = c.onSurfaceVariant)
                }
                Switch(store.haptics, { value ->
                    if (!value) feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff)
                    store.setTouchFeedback(value)
                }, modifier = Modifier.semantics { contentDescription = "Haptics" })
            }
            ActionLine("Replay opening", Icons.Outlined.Replay) { open("welcome") }
        }
        Label("Devices")
        Row(Modifier.padding(horizontal = 20.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .clickable { open("sift") }.heightIn(min = 62.dp), verticalAlignment = Alignment.CenterVertically) {
            PocketArt("sift", Modifier.size(45.dp))
            Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
                Text("Photo & video sync", style = MaterialTheme.typography.titleSmall)
                Text("Connect with Sift on Mac", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            Icon(Icons.Outlined.ChevronRight, null, tint = c.outline)
        }
        Label("Preferred video quality")
        FilterStrip(qualities.map { it.second }, qualities.firstOrNull { it.first == store.preferredHeight }?.second ?: "Best") { label ->
            store.setResolution(qualities.first { it.second == label }.first)
        }
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 36.dp)) {
            Text("You can change this before saving each video.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            HorizontalDivider(Modifier.padding(vertical = 26.dp), color = c.outlineVariant)
            Text(if (engine.supportsSites) "Pocket" else "Pocket Lite", style = MaterialTheme.typography.titleLarge)
            Text(if (engine.supportsSites) "Direct links, media streams and supported video sites."
                else "Direct links, media streams and videos embedded in web pages.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            Text("Downloads go to Downloads/Pocket. Your scans and edits stay where you save them.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 14.dp))
            Text("Pocket reads the clipboard only when you paste. Save media you have permission to keep.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 14.dp))
            Spacer(Modifier.height(15.dp))
            ActionLine("Clear history", Icons.Outlined.History) { confirm = true }
            Text("Version " + BuildConfig.VERSION_NAME, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant,
                modifier = Modifier.padding(top = 22.dp))
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text("Clear history?") },
        text = { Text("Saved files and current downloads will stay in place.") },
        confirmButton = { TextButton({ store.clearHistory(); engine.clearFinished(); confirm = false }) { Text("Clear history") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
