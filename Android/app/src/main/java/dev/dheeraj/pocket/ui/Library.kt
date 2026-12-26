package dev.dheeraj.pocket.ui

import android.graphics.Bitmap
import android.net.Uri
import android.text.format.DateUtils
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.*
import dev.dheeraj.pocket.download.engine.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

private val thumbnailCache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}
private val thumbnailWorkers = Dispatchers.IO.limitedParallelism(2)

@Composable
internal fun rememberFileThumbnail(file: PocketFile, edge: Int): Bitmap? {
    val context = LocalContext.current
    val cacheKey = remember(file, edge) { file.uri.toString() + ":" + file.created + ":" + edge }
    // A selected poster can change in place. Never carry the last bitmap over to the next URI.
    return key(cacheKey) {
        val image by produceState(thumbnailCache.get(cacheKey)) {
            if (value != null) return@produceState
            value = withContext(thumbnailWorkers) {
                try {
                    context.viewerThumbnail(file, edge)?.also { bitmap ->
                        if (bitmap.allocationByteCount <= 1_500_000) thumbnailCache.put(cacheKey, bitmap)
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
                catch (_: OutOfMemoryError) { null }
            }
        }
        image
    }
}

@Composable
internal fun relativeTime(time: Long): String {
    val now by produceState(System.currentTimeMillis(),time) {
        while (true) { kotlinx.coroutines.delay(30_000); value = System.currentTimeMillis() }
    }
    return if (now - time < DateUtils.MINUTE_IN_MILLIS) "just now"
        else DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
}

@Composable
internal fun FileRow(file: PocketFile, onOpen: () -> Unit, onMenu: (() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val icon = when (file.type) {
        "Photos" -> Icons.Outlined.Image
        "Audio" -> Icons.Outlined.GraphicEq
        "Videos" -> Icons.Outlined.Movie
        else -> Icons.Outlined.Description
    }
    val preview = rememberFileThumbnail(file, 132)
    Row(Modifier.fillMaxWidth().heightIn(min = 70.dp).clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button, onClickLabel = file.openLabel, onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceContainer),
            contentAlignment = Alignment.Center) {
            if (preview == null) Icon(icon, null, Modifier.size(22.dp), tint = c.onSurfaceVariant)
            else {
                Image(preview.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                if (file.type == "Videos") PlayBadge(small = true)
            }
        }
        Column(Modifier.padding(horizontal = 13.dp).weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            val date = relativeTime(file.created)
            Text(file.name.substringAfterLast('.', file.type).uppercase().take(8) + "  ·  " + date,
                color = c.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
        if (onMenu != null) {
            IconButton(onMenu) { Icon(Icons.Outlined.MoreHoriz, "Options for " + file.name, tint = c.onSurfaceVariant) }
        } else {
            Icon(Icons.Outlined.NorthEast, null, Modifier.size(17.dp), tint = c.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Library(store: PocketStore, engine: DownloadEngine, records: List<DownloadRecord>,
            onBack: () -> Unit, open: (String, Uri?) -> Unit) {
    var filter by rememberSaveable { mutableStateOf("All") }
    val all = remember(records, store.files, store.siftFiles) {
        (store.files + store.siftFiles + records.savedFiles()).sortedByDescending { it.created }
            .distinctBy { it.uri }.map(PocketFile::withViewerMime)
    }
    val sync by store.sync.state.collectAsState()
    val active = records.filter { it.state.isActive }
    val categories = listOf("All") + listOf("Videos", "Photos", "Documents", "Audio").filter { kind -> all.any { it.type == kind } }
    var selected by remember { mutableStateOf<PocketFile?>(null) }
    val context = LocalContext.current
    val current = if (filter in categories) filter else "All"
    val visible = remember(all, current) { if (current == "All") all else all.filter { it.type == current } }
    Column(Modifier.fillMaxSize()) {
        Header("Saved", onBack) {
            IconButton({ open("gallery",null) }) { Icon(Icons.Outlined.PhotoLibrary,"Photo library") }
            IconButton({ open("sift",null) }) { Icon(Icons.Outlined.Sync, "Photo & video sync") }
            IconButton({ open("queue", null) }) { Icon(Icons.Outlined.Downloading, "Downloads") }
        }
        if (sync.anywhere || sync.indexed > 0) {
            Row(Modifier.padding(horizontal=20.dp,vertical=6.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer).clickable { open("recall",null) }
                .heightIn(min=54.dp).padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search,null,Modifier.size(21.dp))
                Text("Search inside captures",Modifier.weight(1f).padding(start=12.dp),style=MaterialTheme.typography.bodyLarge)
                if (sync.indexed > 0) Text(sync.indexed.toString(),style=MaterialTheme.typography.labelMedium,
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (categories.size > 2) FilterStrip(categories, current) { filter = it }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 48.dp)) {
            items(active, key = { it.id }) { record -> TransferStrip(record) { open("queue", null) } }
            if (visible.isEmpty() && active.isEmpty()) {
                item {
                    Spacer(Modifier.height(56.dp))
                    Icon(Icons.Outlined.FolderOpen, null, Modifier.size(50.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(16.dp))
                    Text("Nothing saved yet", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(8.dp))
                    Text("Your recent exports and downloads will appear here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(24.dp))
                    ToolButton("Browse tools", Icons.Outlined.GridView, { open("tools", null) })
                }
            }
            items(visible, key = { it.uri.toString() }) { file ->
                FileRow(file, { context.openFile(file, photos = visible) }, { selected = file })
            }
        }
    }
    selected?.let { file ->
        ModalBottomSheet(onDismissRequest = { selected = null }, containerColor = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
                Text(file.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(16.dp))
                ActionLine("Use with another tool", Icons.Outlined.AutoAwesomeMotion) { selected = null; open("desk", file.uri) }
                ActionLine(file.openLabel, file.openIcon) { selected = null; context.openFile(file, photos = visible) }
                ActionLine("Share", Icons.Outlined.Share) { selected = null; context.openFile(file, true) }
                if (file.type == "Photos" && file.mime != "image/svg+xml") {
                    ActionLine("Edit a copy", Icons.Outlined.Tune) { selected = null; open("photo",file.uri) }
                    ActionLine("Scan into PDF", Icons.Outlined.DocumentScanner) { selected = null; open("scan",file.uri) }
                }
                if (file.type == "Videos") {
                    ActionLine("Trim video", Icons.Outlined.ContentCut) { selected = null; open("video-trim",file.uri) }
                    ActionLine("Extract audio", Icons.Outlined.GraphicEq) { selected = null; open("video-audio",file.uri) }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                ActionLine("Remove from history", Icons.Outlined.History) {
                    selected = null
                    file.sourceId?.let { engine.remove(it) } ?: store.forget(file.uri)
                }
                Text("The file stays on your device.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
