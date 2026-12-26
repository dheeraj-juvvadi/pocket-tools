package dev.dheeraj.pocket.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.sync.ReadyScreen
import dev.dheeraj.pocket.sync.MediaGallery
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.EventNote
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.*
import dev.dheeraj.pocket.download.engine.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val PocketTool.art: String get() = when (id) {
    "sift" -> "sift"
    "scan" -> "scan"
    "photo" -> "photo"
    "photo-compress" -> "photosize"
    "photo-clean" -> "noinfo"
    "video-frame" -> "still"
    "video-trim" -> "blade"
    "video-mute" -> "silent"
    "video-audio" -> "waveform"
    "text" -> "text"
    "fit" -> "resize"
    "palette" -> "swatch"
    "redact" -> "cover"
    "pdf-sign" -> "sign"
    "stitch" -> "stitch"
    "audio" -> "audio"
    "qr-create" -> "qr"
    "qr-read" -> "readcode"
    "pdf-merge" -> "folio"
    "pdf-split" -> "separate"
    "pdf-organize" -> "itinerary"
    "pdf-compress" -> "clamp"
    "pdf-to-images" -> "pdfphoto"
    "pdf-password" -> "booklock"
    "images-to-pdf" -> "pdf"
    else -> if (id.startsWith("pdf-")) "pdf" else "video"
}

internal val PocketTool.shortName: String get() = when (id) {
    "photo" -> "Edit a photo"
    "scan" -> "Scan a PDF"
    "photo-clean" -> "Strip metadata"
    "pdf-to-images" -> "PDF to photos"
    "qr-read" -> "Read a QR"
    else -> title
}

@Composable
fun Home(
    store: PocketStore, records: List<DownloadRecord>, open: (String) -> Unit,
    paste: () -> Unit, choose: () -> Unit, onFile: (PocketFile) -> Unit
) {
    var tab by rememberSaveable { mutableIntStateOf(2) }
    val tabs=rememberSaveableStateHolder()
    val requests by store.sync.ready.state.collectAsStateWithLifecycle()
    BackHandler(tab!=2) { tab=2 }
    val active = records.firstOrNull { it.state == DownloadState.RUNNING } ?: records.firstOrNull { it.state.isActive }
    val recent = remember(records, store.files, store.siftFiles) { (store.files + store.siftFiles + records.savedFiles()).sortedByDescending { it.created }.distinctBy { it.uri }.take(3) }
    val quick = remember(store.pinned) {
        (store.pinned + listOf("download", "scan", "photo", "fit")).distinct().mapNotNull(ToolCatalog::find).take(4)
    }
    LaunchedEffect(store.art) {
        // Start with the visible rows the user will see on the next screen.
        store.art.warmTools(6)
    }
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < 690.dp
        val height = maxHeight - 46.dp
        val hero = (height * if (active != null) .21f else .279f).coerceIn(135.dp,258.dp)
        val tile = (height * .144f).coerceIn(77.dp,143.dp)
        val wide = maxWidth >= 560.dp
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                tabs.SaveableStateProvider(tab) {
                    Column(Modifier.fillMaxSize()) {
                        if (tab==2) Row(Modifier.fillMaxWidth().padding(start = 17.dp, end = 14.dp, top = 9.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton({ open("voices") }) { PocketArt(store.sound.voice.art, Modifier.size(45.dp).semantics { contentDescription = "Voices and sounds" }) }
                            Column(Modifier.weight(1f).padding(start = 7.dp)) {
                                Text(remember { LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, d MMM", Locale.getDefault())) },
                                    style = t.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Pocket", style = t.headlineMedium, maxLines = 1)
                            }
                            HomeButton("Saved files", Icons.Outlined.FolderOpen) { open("library") }
                            HomeButton("Downloads", Icons.Outlined.FileDownload) { open("queue") }
                            Box {
                                HomeButton("Settings", Icons.Outlined.Tune) { open("settings") }
                                val update by store.updates.state.collectAsState()
                                if (update.pending) Box(Modifier.align(Alignment.TopEnd).padding(top=5.dp,end=5.dp)
                                    .size(10.dp).background(c.primary,CircleShape).semantics { contentDescription="Update available" })
                            }
                        }
                        if (tab==1) {
                            MediaGallery(store.sync,{ tab=2 },{ open("sift") },embedded=true) { uri ->
                                onFile(PocketFile(uri,"Photo or video","application/octet-stream",System.currentTimeMillis()))
                            }
                            return@Column
                        }
                        if (tab==0) {
                            ReadyScreen(store,open,onFile)
                            return@Column
                        }
                        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp).padding(bottom = 12.dp)) {
                            if (active != null) TransferStrip(active) { open("queue") }
                            if (recent.isEmpty()) {
                                EmptyPocket(Modifier.fillMaxWidth().height(hero), choose)
                                Text("Open a file to see what you can do with it.", style = t.bodyMedium,
                                    color = c.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                            } else {
                                FileFan(recent, Modifier.fillMaxWidth().height(hero), onFile)
                            }
                            Row(Modifier.fillMaxWidth().padding(top = if (short) 8.dp else 15.dp).heightIn(min = 52.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(if (store.pinned.isEmpty()) "Quick tools" else "Your tools", Modifier.weight(1f),
                                    style = t.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                TextButton({ open("tools") }, contentPadding = PaddingValues(horizontal = 2.dp, vertical = 9.dp)) {
                                    Text("All tools")
                                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp))
                                }
                            }
                            for (row in quick.chunked(if (wide) 4 else 2)) {
                                Row(Modifier.fillMaxWidth().padding(bottom = if (short) 9.dp else 14.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    for (tool in row) {
                                        key(tool.id) {
                                            Column(Modifier.weight(1f).clip(RoundedCornerShape(23.dp))
                                                .clickable(role = Role.Button) { open(tool.id) },
                                                horizontalAlignment = Alignment.CenterHorizontally) {
                                                Box(Modifier.fillMaxWidth().height(tile).clip(RoundedCornerShape(23.dp))
                                                    .background(c.surfaceContainer), contentAlignment = Alignment.Center) {
                                                    PocketArt(tool.art, Modifier.size(tile * .77f))
                                                }
                                                Text(tool.shortName, style = t.titleSmall, textAlign = TextAlign.Center, maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 7.dp, bottom = 1.dp))
                                            }
                                        }
                                    }
                                }
                            }
                            if (wide || store.pinned.size > quick.size) HomeExtras(store, quick, open, wide)
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(paste, Modifier.weight(1f).heightIn(min = 55.dp), contentPadding = PaddingValues(10.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(containerColor = c.primaryContainer, contentColor = c.primary)) {
                                Icon(Icons.Outlined.Link, null, Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Paste link", textAlign = TextAlign.Center)
                            }
                            Button(choose, Modifier.weight(1f).heightIn(min = 55.dp), contentPadding = PaddingValues(10.dp)) {
                                Icon(Icons.Outlined.Add, null, Modifier.size(22.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("Open file", textAlign = TextAlign.Center)
                            }
                        }
                    }
                }
            }
            HomeTabs(tab,requests.items.size) { tab=it }
        }
    }
}

@Composable
internal fun HomeTabs(tab: Int,count: Int,select: (Int)->Unit) {
    val c=MaterialTheme.colorScheme
    val touch=LocalHapticFeedback.current
    val position by animateFloatAsState(tab.toFloat(),tween(230,easing=QuickOut),label="Current page")
    val icons=listOf(Icons.AutoMirrored.Outlined.EventNote,Icons.Outlined.PhotoLibrary,Icons.Outlined.GridView)
    Box(Modifier.fillMaxWidth().background(c.background)) {
        HorizontalDivider(color=c.outlineVariant.copy(alpha=.7f),thickness=.65.dp)
        Box(Modifier.padding(horizontal=12.dp,vertical=5.dp).fillMaxWidth()) {
            Box(Modifier.fillMaxWidth(1f/3f).height(36.dp)
                .graphicsLayer { translationX=size.width*position },contentAlignment=Alignment.Center) {
                Box(Modifier.size(61.dp,32.dp).background(c.primary.copy(alpha=.14f),CircleShape))
            }
            Row(Modifier.fillMaxWidth()) {
                listOf("Ready","Photos","Tools").forEachIndexed { i,title ->
                    val active=i==tab
                    val ink=if (active) c.primary else c.onSurfaceVariant
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).semantics { selected=active }
                        .clickable(role=Role.Tab) {
                            if (!active) {
                                touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                select(i)
                            }
                        },horizontalAlignment=Alignment.CenterHorizontally) {
                        Box(Modifier.height(36.dp),contentAlignment=Alignment.Center) {
                            Icon(icons[i],null,Modifier.size(22.dp),tint=ink)
                            if (i==0 && count>0) {
                                Text(count.toString(),style=MaterialTheme.typography.labelSmall,color=c.onPrimary,
                                    modifier=Modifier.offset(x=17.dp,y=(-8).dp).background(c.primary,CircleShape)
                                        .padding(horizontal=5.dp))
                            }
                        }
                        Text(title,style=MaterialTheme.typography.labelMedium,color=ink,maxLines=1)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeButton(title: String, symbol: androidx.compose.ui.graphics.vector.ImageVector, action: () -> Unit) {
    IconButton(action) {
        Box(Modifier.size(41.dp).background(MaterialTheme.colorScheme.surfaceContainer, CircleShape),
            contentAlignment = Alignment.Center) { Icon(symbol, title, Modifier.size(21.dp)) }
    }
}

@Composable
private fun HomeExtras(store: PocketStore, quick: List<PocketTool>, open: (String) -> Unit, wide: Boolean) {
    val defaults = if (wide) listOf("text", "qr-create", "pdf-merge", "video-trim") else emptyList()
    val visible = (store.pinned + defaults).distinct().mapNotNull(ToolCatalog::find).filter { it !in quick }
    if (visible.isNotEmpty()) {
        Text("More tools", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp))
        visible.forEach { tool -> ActionLine(tool.title, tool.icon) { open(tool.id) } }
    }
}

@Composable
private fun EmptyPocket(modifier: Modifier, choose: () -> Unit) {
    val arrive = remember { Animatable(0f) }
    LaunchedEffect(Unit) { arrive.animateTo(1f, tween(230, easing = QuickOut)) }
    BoxWithConstraints(modifier.clip(RoundedCornerShape(24.dp)).semantics { contentDescription = "Choose a file" }
        .clickable(role = Role.Button, onClick = choose), contentAlignment = Alignment.Center) {
        listOf("pdf", "photo", "folder").forEachIndexed { index, name ->
            PocketArt(name, Modifier.size(maxHeight * if (index == 2) .82f else .6f).graphicsLayer {
                val sign = when (index) { 0 -> -1f; 1 -> 1f; else -> 0f }
                translationX = sign * .53f * size.width * arrive.value
                translationY = (if (index == 2) .081f else -.112f) * size.height
                rotationZ = 17f * sign * arrive.value
            })
        }
    }
}

@Composable
fun TransferStrip(record: DownloadRecord, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val fraction = record.progress?.fraction
    val label = when {
        record.state == DownloadState.WAITING_FOR_NETWORK -> "Waiting for connection"
        record.state == DownloadState.QUEUED -> "Queued"
        record.progress?.stage == TransferProgress.Stage.PROCESSING -> "Finishing"
        fraction != null -> ((fraction * 100).toInt().coerceIn(0, 100)).toString() + "%"
        else -> "Saving"
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
        .padding(vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(record.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge)
            Text(label, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelMedium, color = c.primary)
        }
        Spacer(Modifier.height(10.dp))
        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().height(3.dp))
    }
}
