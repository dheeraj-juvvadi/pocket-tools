package dev.dheeraj.pocket.sync

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.download.ui.formatBytes
import dev.dheeraj.pocket.ui.*
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*

private fun number(n: Int) = NumberFormat.getIntegerInstance().format(n)
private fun date(value: Long, month: Boolean = false) =
    if (value <= 0) "Undated" else Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern(if (month) "MMMM yyyy" else "d MMM yyyy  ·  h:mm a",Locale.getDefault()))

private val thumbnails = Dispatchers.IO.limitedParallelism(3)

@Composable
private fun MediaPicture(tile: MediaTile, sync: SiftSync, modifier: Modifier, fit: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val entry = tile.item
    val picture by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null,entry.id,entry.image != null,tile.saved) {
        value = null
        if (tile.local == null && tile.saved == null && entry.image == null) delay(160)
        value = withContext(thumbnails) {
            val data = sync.thumbnail(tile) ?: return@withContext null
            BitmapFactory.decodeByteArray(data,0,data.size)?.asImageBitmap()
        }
    }
    val opacity by animateFloatAsState(if (picture == null) 0f else 1f,tween(155),label="Reveal preview")
    Box(modifier.background(c.surfaceContainer),contentAlignment=Alignment.Center) {
        if (picture == null) {
            Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(6.dp)) {
                Icon(if (entry.kind=="video") Icons.Outlined.Movie else Icons.Outlined.Image,null,
                    Modifier.size(22.dp),tint=c.onSurfaceVariant)
                Spacer(Modifier.height(5.dp))
                Text(entry.name,style=MaterialTheme.typography.labelSmall,maxLines=1,overflow=TextOverflow.Ellipsis,color=c.onSurfaceVariant)
            }
        }
        picture?.let {
            Image(it,null,Modifier.fillMaxSize().graphicsLayer { alpha=opacity },
                contentScale=if (fit) ContentScale.Fit else ContentScale.Crop)
        }
    }
}

@Composable
private fun RowScope.GallerySource(mac: Boolean, selected: Boolean, count: Int, choose: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val feedback = LocalHapticFeedback.current
    val title = if (mac) "Mac" else "This phone"
    val ink = if (selected) c.onSurface else c.onSurfaceVariant
    val fraction by animateFloatAsState(if (selected) 1f else 0f,tween(180),label="Source indicator")
    Column(Modifier.weight(1f).semantics { this.selected=selected }.clickable(role=Role.Tab) {
        if (!selected) feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
        choose()
    },horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.heightIn(min=52.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            Icon(if (mac) Icons.Outlined.LaptopMac else Icons.Outlined.PhoneAndroid,null,Modifier.size(19.dp),tint=ink)
            Text(title,style=t.titleSmall,color=ink)
            if (count > 0) Text(number(count),style=t.labelSmall,color=c.onSurfaceVariant)
        }
        Box(Modifier.height(2.dp).fillMaxWidth().background(c.outlineVariant),contentAlignment=Alignment.Center) {
            Box(Modifier.fillMaxWidth().height(2.dp).graphicsLayer { scaleX=fraction }.background(c.primary))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaGallery(sync: SiftSync, back: () -> Unit, connect: () -> Unit, open: (Uri) -> Unit) {
    val state by sync.state.collectAsStateWithLifecycle()
    var mac by rememberSaveable { mutableStateOf(state.mediaLink) }
    var text by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf("All") }
    var more by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<MediaShelf?>(null) }
    var selected by remember { mutableStateOf<MediaTile?>(null) }
    var loading by remember { mutableStateOf(true) }
    var shelf by remember { mutableStateOf(MediaShelf()) }
    var first by remember { mutableIntStateOf(0) }
    val grid = rememberLazyGridState()
    val page by remember { derivedStateOf { grid.firstVisibleItemIndex / 48 } }
    val month by remember { derivedStateOf {
        shelf.items.getOrNull(grid.firstVisibleItemIndex-first)?.item?.let { date(it.date,true) }.orEmpty()
    } }
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val touch = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val active = if (mac) state.mediaLink else state.allMedia && state.access != MediaAccess.None
    LaunchedEffect(mac,kind,text) { grid.scrollToItem(0) }
    LaunchedEffect(mac,kind,text,active,page,state.mediaRevision) {
        if (!active) { shelf=MediaShelf(); loading=false; return@LaunchedEffect }
        if (text.isNotBlank()) delay(125)
        val position = maxOf(0,(page-1)*48)
        val video = when (kind) { "Videos" -> true; "Photos" -> false; else -> null }
        try {
            val items = sync.gallery(mac,text,video,144,position)
            shelf = items
            first = position
            selected?.let { previous ->
                val fresh = items.items.firstOrNull { it.item.id == previous.item.id }
                if (fresh != null) {
                    if (previous.saved == null && fresh.saved != null) touch.performHapticFeedback(HapticFeedbackType.Confirm)
                    selected = fresh
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { sync.problem("Couldn’t read the library. Sync again to retry.") }
        finally { loading = false }
    }

    Column(Modifier.fillMaxSize()) {
        Header("Library",back) {
            if (state.busy) CircularProgressIndicator(Modifier.padding(end=12.dp).size(19.dp),strokeWidth=2.dp)
            else if (state.mac != null) IconButton({ sync.start() }) { Icon(Icons.Outlined.Sync,"Sync now") }
            Box {
                IconButton({ more=true }) { Icon(Icons.Outlined.MoreHoriz,"Library options") }
                DropdownMenu(expanded=more,onDismissRequest={ more=false }) {
                    DropdownMenuItem(text={ Text("Sync settings") },leadingIcon={ Icon(Icons.Outlined.Settings,null) },
                        onClick={ more=false; connect() })
                    if (state.mediaLink && state.media.mac > 0) DropdownMenuItem(
                        text={ Text(if (state.media.bulk) "Stop saving all" else "Save all from Mac…") },
                        leadingIcon={ Icon(Icons.Outlined.Download,null) },onClick={
                            more=false
                            if (state.media.bulk) sync.saveAllOriginals(false)
                            else scope.launch { dialog=sync.gallery(true,"",null,1) }
                        })
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal=20.dp)) {
            GallerySource(false,!mac,state.media.local) { mac=false; focus.clearFocus() }
            GallerySource(true,mac,state.media.mac) { mac=true; focus.clearFocus() }
        }
        if (active) {
            BasicTextField(text,{ text=it.take(150) },Modifier.fillMaxWidth().padding(horizontal=20.dp).padding(top=16.dp)
                .semantics { contentDescription="Search library" },singleLine=true,textStyle=t.bodyLarge.copy(color=c.onSurface),
                cursorBrush=SolidColor(c.primary),keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
                keyboardActions=KeyboardActions(onSearch={ focus.clearFocus() }),decorationBox={ input ->
                    Row(Modifier.heightIn(min=52.dp).fillMaxWidth().background(c.surfaceContainer,RoundedCornerShape(16.dp))
                        .padding(start=15.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Search,null,Modifier.size(20.dp),tint=c.onSurfaceVariant)
                        Box(Modifier.weight(1f).padding(horizontal=10.dp)) {
                            if (text.isEmpty()) Text(if (mac) "Name, date, scene or colour" else "Filename, date or “last week”",style=t.bodyMedium,color=c.onSurfaceVariant)
                            input()
                        }
                        if (text.isNotEmpty()) IconButton({ text="" }) { Icon(Icons.Outlined.Close,"Clear search",Modifier.size(18.dp)) }
                    }
                })
            FilterStrip(listOf("All","Photos","Videos"),kind) { kind=it; focus.clearFocus() }
            AnimatedVisibility(mac && state.media.pending > 0) {
                Row(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Outlined.FileDownload,null,Modifier.size(17.dp),tint=c.primary)
                    val label = if (state.problem != null) state.problem.orEmpty()
                        else if (state.mediaWaiting && !state.busy) "Waiting for Wi-Fi or your Mac"
                        else if (state.busy) "Saving originals" else "Queued for sync"
                    Text(label + " · " + number(state.media.pending),Modifier.weight(1f).padding(start=6.dp),style=t.bodySmall)
                    if (state.media.bulk) TextButton({ sync.saveAllOriginals(false) }) { Text("Stop") }
                }
            }
        }
        if (!active || shelf.count == 0) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp)) {
                Spacer(Modifier.height(22.dp))
                PocketArt("sift",Modifier.size(90.dp))
                Spacer(Modifier.height(14.dp))
                Text(when {
                    !active && mac -> "Bring your Mac along"
                    !active -> "Choose your library"
                    loading -> "Looking for photos"
                    text.isNotBlank() || kind!="All" -> "No matches"
                    mac -> "Waiting for Sift"
                    else -> "No media yet"
                },style=t.headlineMedium)
                Spacer(Modifier.height(7.dp))
                Text(when {
                    !active && mac -> "Pair with Sift to browse your Mac’s photos and videos here."
                    !active -> "Choose all photos and videos or select the ones you’d like to share."
                    text.isNotBlank() || kind!="All" -> "Try a different name or clear the filters."
                    mac -> "Keep Sift open while the first previews arrive. Your originals stay on the Mac until you save them."
                    else -> "Your accessible photos and videos will appear here."
                },style=t.bodyMedium,color=c.onSurfaceVariant)
                Spacer(Modifier.height(20.dp))
                if (!active) ToolButton("Sync settings",Icons.Outlined.Sync,connect)
                else if (text.isNotBlank() || kind!="All") TextButton({ text=""; kind="All" }) { Text("Clear filters") }
                else if (mac && !state.busy) TextButton({ sync.start() }) { Text("Sync now") }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal=20.dp).padding(top=5.dp,bottom=12.dp),
                verticalAlignment=Alignment.CenterVertically) {
                Text(month,Modifier.weight(1f),style=t.titleLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(number(shelf.count) + if (shelf.count==1) " item" else " items",style=t.labelMedium,color=c.onSurfaceVariant)
            }
            LazyVerticalGrid(columns=GridCells.Adaptive(105.dp),state=grid,
                contentPadding=PaddingValues(start=8.dp,end=8.dp,bottom=40.dp),modifier=Modifier.weight(1f),
                horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                items(shelf.count) { i ->
                    val tile = shelf.items.getOrNull(i-first)
                    val base=Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                    if (tile == null) Box(base.background(c.surfaceContainer))
                    else key(tile.item.id) {
                        Box(base.clickable(role=Role.Button) {
                            focus.clearFocus()
                            touch.performHapticFeedback(HapticFeedbackType.ContextClick)
                            selected=tile
                        }.semantics { contentDescription=tile.item.name }) {
                            MediaPicture(tile,sync,Modifier.matchParentSize())
                            if (tile.item.kind=="video") Icon(Icons.Outlined.PlayArrow,null,Modifier.align(Alignment.BottomStart)
                                .padding(6.dp).size(23.dp).background(Color.Black.copy(alpha=0.54f),CircleShape).padding(3.dp),tint=Color.White)
                            if (tile.saved!=null || tile.wanted!=0) Icon(when {
                                tile.saved!=null -> Icons.Outlined.Check
                                tile.wanted<0 -> Icons.Outlined.ErrorOutline
                                else -> Icons.Outlined.Downloading
                            },if (tile.saved!=null) "Saved" else "Transfer status",Modifier.align(Alignment.TopEnd).padding(6.dp)
                                .size(23.dp).background(c.surface,CircleShape).padding(4.dp),tint=c.onSurface)
                        }
                    }
                }
            }
        }
    }
    selected?.let { item ->
        ModalBottomSheet(onDismissRequest={ selected=null },sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),containerColor=c.surface) {
            MediaDetail(item,sync,{ selected=null },open)
        }
    }
    dialog?.let { all ->
        AlertDialog(onDismissRequest={ dialog=null },title={ Text("Save originals from Mac?") },
            text={ Text(number(all.count) + " items · " + formatBytes(all.bytes) + " of known sizes. New media will follow. " +
                (if (state.mobile) "Mobile data is on. " else "Transfers wait for Wi-Fi. ") +
                "You can stop anytime and keep saved copies.") },
            confirmButton={ TextButton({ dialog=null; sync.saveAllOriginals(true) }) { Text("Save all") } },
            dismissButton={ TextButton({ dialog=null }) { Text("Cancel") } })
    }
}

@Composable
private fun MediaDetail(tile: MediaTile, sync: SiftSync, close: () -> Unit, open: (Uri) -> Unit) {
    val file = tile.item
    val uri = tile.saved ?: tile.local
    val touch = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).padding(bottom=32.dp)) {
        MediaPicture(tile,sync,Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(18.dp)),fit=true)
        Spacer(Modifier.height(19.dp))
        Text(file.name,style=t.titleLarge,maxLines=2,overflow=TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(date(file.date) + "  ·  " + (if (file.size>0) formatBytes(file.size) else "Apple Photos"),
            style=t.bodyMedium,color=c.onSurfaceVariant)
        Spacer(Modifier.height(17.dp))
        when {
            uri != null -> ToolButton("Open in Pocket",Icons.AutoMirrored.Outlined.OpenInNew,{ close(); open(uri) },Modifier.fillMaxWidth())
            tile.wanted>0 -> {
                if (tile.offset>0 && file.size>0)
                    LinearProgressIndicator(progress={ tile.offset.toFloat()/file.size },modifier=Modifier.fillMaxWidth())
                Text(if (tile.offset>0) formatBytes(tile.offset) + " received" else "Waiting for the original from Sift",
                    Modifier.padding(vertical=10.dp),style=t.bodyMedium,color=c.onSurfaceVariant)
                OutlinedButton({ sync.saveOriginal(file.id,cancel=true) },Modifier.fillMaxWidth().heightIn(min=50.dp)) { Text("Cancel transfer") }
            }
            else -> {
                if (tile.wanted<0) Text("Sift couldn’t open this file. Check the original and retry.",
                    style=t.bodyMedium,color=c.onSurfaceVariant,modifier=Modifier.padding(bottom=12.dp))
                ToolButton(if (tile.wanted<0) "Retry download" else "Save original",Icons.Outlined.Download,{
                    touch.performHapticFeedback(HapticFeedbackType.Confirm)
                    sync.saveOriginal(file.id)
                },Modifier.fillMaxWidth())
            }
        }
    }
}
