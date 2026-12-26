package dev.dheeraj.pocket.sync

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.dheeraj.pocket.ui.openFile
import java.time.LocalDate
import java.time.ZoneId
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.PocketStore
import dev.dheeraj.pocket.download.ui.formatBytes
import dev.dheeraj.pocket.inferMime
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.QuickOut
import kotlinx.coroutines.*

private fun size(n: Int) = formatBytes(n.toLong())
private fun ReadyNeed.limits() = listOfNotNull(
    formats.takeIf { it.isNotEmpty() }?.joinToString(" or ") { it.uppercase() },
    maxBytes.takeIf { it>0 }?.let { "Up to "+size(it) },
).joinToString(" · ")

@Composable
internal fun ReadyScreen(store: PocketStore, open: (String)->Unit, use: (PocketFile)->Unit) {
    val client=store.sync.ready
    val view by client.state.collectAsStateWithLifecycle()
    val sync by store.sync.state.collectAsStateWithLifecycle()
    ReadyBoard(store,open,use,view,sync)
}

@Composable internal fun ReadyBoard(store: PocketStore,open: (String)->Unit,use: (PocketFile)->Unit,
                                    view: ReadyView,sync: SyncState) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val touch=LocalHapticFeedback.current
    val client=store.sync.ready
    var refresh by remember { mutableIntStateOf(0) }
    var checking by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<String?>(null) }
    var pickerFile by rememberSaveable { mutableStateOf("") }
    var pickerNeed by rememberSaveable { mutableStateOf("") }
    val saved = remember { mutableStateMapOf<String,SavedReady>() }
    var menu by remember { mutableStateOf(false) }
    var adaptive by rememberSaveable { mutableStateOf(client.adaptive) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    var selected by rememberSaveable { mutableStateOf("") }
    var orderMenu by remember { mutableStateOf(false) }
    var dateFirst by rememberSaveable { mutableStateOf(!client.adaptive) }
    var expanded by rememberSaveable { mutableStateOf("") }
    val cards=remember(view.items,adaptive,dateFirst,selected) {
        val all=view.ordered(adaptive).filter { selected.isBlank() || it.dueDate==selected }
        if (dateFirst) all.sortedBy { it.dueDate.ifEmpty { "9999-12-31" } } else all
    }
    val date=remember(selected) { selected.takeIf { it.isNotBlank() }?.let(LocalDate::parse) }
    val formatter=remember { DateTimeFormatter.ofPattern("EEE, d MMM",Locale.ENGLISH) }
    val current by rememberUpdatedState(view)
    LifecycleResumeEffect(sync.anywhere,view.available,view.enabled) {
        today=LocalDate.now()
        val task=scope.launch {
            val connected=sync.anywhere && view.available && view.enabled
            if (connected && System.currentTimeMillis()/1000L-view.checked>900) client.refresh(observe=true)
            while (isActive) {
                val now=Instant.now()
                val midnight=LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
                val read=if (connected) current.observeAt(now.epochSecond) else Long.MAX_VALUE
                delay((minOf(read,midnight)*1000L-now.toEpochMilli()).coerceAtLeast(2000L))
                today=LocalDate.now()
                if (connected && read<=midnight) client.refresh(observe=true)
            }
        }
        onPauseOrDispose { task.cancel() }
    }
    var note by remember { mutableStateOf<String?>(null) }
    val t=MaterialTheme.typography
    val c=MaterialTheme.colorScheme
    fun export(file: ReadyFile,need: ReadyNeed?,target: Uri?=null) {
        if (saving!=null) return
        saving=file.id
        note=null
        scope.launch {
            try {
                val result=client.save(file,need,target)
                store.addFile(result.uri,result.name)
                saved[file.id+if (need?.canResize(file)==true) need.maxBytes.toString() else ""]=result
                touch.performHapticFeedback(HapticFeedbackType.Confirm)
                store.sound.finished("sift")
                note=if (target!=null) "Saved · "+size(result.bytes) else "Saved to Downloads › Pocket · "+size(result.bytes)
            } catch (cancel:CancellationException) { throw cancel }
            catch (_:Exception) { note="Couldn’t save this file. Check your connection, sync settings and free space." }
            finally { saving=null }
        }
    }
    val destination=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val file=view.files.firstOrNull { it.id==pickerFile }
        if (file!=null && uri!=null) {
            val need=view.items.firstOrNull { it.id==pickerNeed }?.needs?.firstOrNull { it.kind==file.kind }
            export(file,need,uri)
        }
        pickerFile="";pickerNeed=""
    }
    fun choose(file: ReadyFile,need: ReadyNeed?,card: String) {
        val resized=need?.canResize(file)==true
        val result=saved[file.id+if (resized) need.maxBytes.toString() else ""]
        if (result!=null) {
            val mime=inferMime(result.name)
            val entry=PocketFile(result.uri,result.name,mime,System.currentTimeMillis())
            if (file.image || mime=="application/pdf") context.openFile(entry) else use(entry)
        } else if (Build.VERSION.SDK_INT>=29) export(file,need)
        else {
            pickerFile=file.id
            pickerNeed=card
            destination.launch(if (resized) file.name.substringBeforeLast('.')+"-upload.jpg" else file.name)
        }
    }
    var consumedRefresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh,sync.anywhere) {
        if (!sync.anywhere) return@LaunchedEffect
        val manual=refresh!=consumedRefresh
        consumedRefresh=refresh
        checking=true
        try {
            client.local()
            val last=client.state.value.checked
            val waiting=client.refresh(force=manual)
            if (waiting && client.state.value.checked==last) {
                for (pause in longArrayOf(3,4,5,6,7,8,8,10,10,12,12,15,15,20,25,30)) {
                    delay(pause*1000)
                    client.refresh(observe=true)
                    val next=client.state.value
                    if (next.checked!=last || next.activity?.running==false || next.note!=null || !next.available) break
                }
            }
        } finally { checking=false }
    }

    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(start=20.dp,end=20.dp,top=6.dp,bottom=38.dp),
        verticalArrangement=Arrangement.spacedBy(15.dp)) {
        item("agenda") {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Ready",style=t.titleMedium)
                    if (view.available && sync.anywhere) {
                        val now=System.currentTimeMillis()
                        val whenText=when {
                            view.updated<=0 -> ""
                            now/1000-view.updated in 0..59 -> "Just now"
                            else -> DateUtils.getRelativeTimeSpanString(view.updated*1000L,
                                now,DateUtils.MINUTE_IN_MILLIS).toString()
                        }
                        val summary=(view.sources+whenText).filter(String::isNotBlank).joinToString(" · ")
                        val activity=view.activity
                        val line=when {
                            !view.enabled -> "Suggestions paused"
                            view.note!=null -> "Saved on this phone"
                            activity!=null && (checking || activity.running) -> activity.label
                            checking -> "Checking for updates"
                            activity?.running==false && System.currentTimeMillis()/1000-activity.at in 0..599 -> activity.label
                            summary.isNotBlank() -> summary
                            else -> "No recent check"
                        }
                        Crossfade(line,Modifier.fillMaxWidth().semantics { liveRegion=LiveRegionMode.Polite },
                            animationSpec=tween(if (ValueAnimator.areAnimatorsEnabled()) 160 else 0,easing=QuickOut),
                            label="Ready activity") { text ->
                            Text(text,style=t.bodySmall,color=c.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
                if (checking) CircularProgressIndicator(Modifier.padding(12.dp).size(21.dp),strokeWidth=2.dp)
                else if (sync.anywhere) IconButton({ refresh++ }) { Icon(Icons.Outlined.Refresh,"Check for requests") }
                Box {
                    IconButton({ menu=true }) { Icon(Icons.Outlined.MoreHoriz,"Request options") }
                    DropdownMenu(menu,onDismissRequest={ menu=false }) {
                        if (sync.anywhere && view.available && view.enabled) {
                            Column(Modifier.padding(horizontal=16.dp,vertical=10.dp)) {
                                Text("Sonnet 5.6 · Every 5 hours",style=t.labelLarge,color=c.onSurface)
                                if (view.nextCheck>0) {
                                    val at=view.nextCheck*1000L
                                    val label=if (at>System.currentTimeMillis()) {
                                        val flags=DateUtils.FORMAT_SHOW_TIME or
                                            (if (DateUtils.isToday(at)) 0 else DateUtils.FORMAT_SHOW_WEEKDAY)
                                        "Next check " + DateUtils.formatDateTime(context,at,flags)
                                    } else "Waiting for the latest check"
                                    Text(label,style=t.bodySmall,color=c.onSurfaceVariant)
                                }
                            }
                            HorizontalDivider(color=c.outlineVariant)
                        }
                        DropdownMenuItem({ Text(if (adaptive) "Use fixed list" else "Use adaptive layout") },onClick={
                            menu=false
                            adaptive=!adaptive
                            dateFirst=!adaptive
                            client.adaptive=adaptive
                            touch.performHapticFeedback(HapticFeedbackType.Confirm)
                        })
                        DropdownMenuItem({ Text("Sync settings") },onClick={ menu=false; open("sift") })
                        if (view.hidden>0) DropdownMenuItem({ Text("Show completed requests") },onClick={
                            menu=false;scope.launch { client.dismiss(null) }
                        })
                    }
                }
            }
            if (view.available && sync.anywhere) {
                Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.TopCenter) {
                    AgendaPaper(view.items,today,date,onSelect={ selected=it?.toString().orEmpty(); expanded="" })
                }
            }
        }
        val message=note ?: view.note ?: if (view.stale) "Couldn’t check all sources. Showing your last requests." else null
        if (message!=null) item {
            Text(message,style=t.bodyMedium,color=c.onSurfaceVariant,modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite })
        }
        if (!sync.anywhere || !view.available || view.items.isEmpty()) item {
            val connected=sync.anywhere && view.available
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(c.surfaceContainer).padding(20.dp)) {
                if (!connected) PocketArt("sift",Modifier.size(76.dp))
                if (!connected) Spacer(Modifier.height(12.dp))
                Text(when {
                    connected && !view.enabled -> "Suggestions paused"
                    connected && (view.note!=null || view.stale) -> "No saved requests"
                    connected && checking -> "Looking for requests"
                    connected && view.updated==0L -> "No requests yet"
                    connected -> "You’re caught up"
                    !sync.anywhere -> "Bring your documents along"
                    checking -> "Checking with Sift…"
                    else -> "Waiting for your files"
                },style=t.titleLarge)
                Spacer(Modifier.height(7.dp))
                Text(when {
                    connected && !view.enabled -> "Choose WhatsApp or Gmail in Sift to resume checks."
                    connected -> "New forms will appear here with the files they ask for."
                    !sync.anywhere -> "Pair with Sift and select Share Ready. Your résumé, photos and other saved files will be available even when your Mac is off."
                    else -> "Keep Sift open for your first sync. Check that Share Ready is selected when you pair."
                },style=t.bodyMedium,color=c.onSurfaceVariant)
                if (!connected) {
                    Spacer(Modifier.height(11.dp))
                    Button({ open("sift") }) { Text(if (sync.anywhere) "Sync settings" else "Pair with Sift") }
                }
            }
        }
        if (view.items.isNotEmpty() || date!=null) item("upcoming") {
            Row(Modifier.fillMaxWidth().heightIn(min=42.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(date?.format(formatter) ?: "Upcoming",style=t.titleMedium,modifier=Modifier.weight(1f))
                if (date!=null) {
                    TextButton({ selected="" }) { Text("Show all") }
                } else Box {
                    Row(Modifier.clip(RoundedCornerShape(36.dp)).clickable(role=Role.Button) { orderMenu=true }
                        .background(c.surfaceContainer).padding(horizontal=11.dp,vertical=7.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(if (dateFirst) "By date" else if (adaptive) "For you" else "Latest",style=t.labelMedium)
                        Icon(Icons.Outlined.KeyboardArrowDown,"Change order",Modifier.size(16.dp))
                    }
                    DropdownMenu(orderMenu,{ orderMenu=false }) {
                        DropdownMenuItem({ Text("By date") },onClick={ dateFirst=true;orderMenu=false })
                        DropdownMenuItem({ Text(if (adaptive) "For you" else "Latest") },onClick={ dateFirst=false;orderMenu=false })
                    }
                }
            }
            if (date!=null && cards.isEmpty()) Text("Nothing due on this day.",color=c.onSurfaceVariant,style=t.bodyMedium)
        }
        items(cards,key={ "request-"+it.id }) { card ->
            val detail=expanded==card.id || (expanded.isEmpty() && !dateFirst && card.focus)
            Column(Modifier.fillMaxWidth().animateItem()) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).clickable(role=Role.Button) {
                    expanded=if (detail) "closed" else card.id
                    touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    ReadyStamp(card)
                    Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
                        Text(card.title,style=t.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                        val day=card.dueDate.takeIf { it.isNotBlank() }?.let { LocalDate.parse(it).format(formatter) }
                        Text((day ?: card.deadline.ifEmpty { card.attribution }),style=t.bodySmall,color=c.onSurfaceVariant,
                            maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                    val maxBytes=card.needs.firstOrNull { it.maxBytes>0 }?.maxBytes
                    if (maxBytes!=null) Text(size(maxBytes),style=t.labelMedium)
                    Icon(if (detail) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        if (detail) "Collapse request" else "View request",Modifier.size(18.dp),c.onSurfaceVariant)
                }
                AnimatedVisibility(detail,enter=fadeIn(tween(150))+expandVertically(tween(235,easing=QuickOut)),
                    exit=fadeOut(tween(100))+shrinkVertically(tween(185,easing=QuickOut))) {
                    RequestCard(card,view.files,saving,saved,adaptive,true,onSave={ file,need -> choose(file,need,card.id) },onDone={
                        touch.performHapticFeedback(HapticFeedbackType.Confirm)
                        scope.launch { client.dismiss(card.id) }
                    })
                }
            }
        }
        if (view.files.isNotEmpty()) {
            item {
                Row(Modifier.padding(top=5.dp).fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("My files",style=t.headlineSmall,modifier=Modifier.weight(1f))
                    Icon(Icons.Outlined.CloudDone,"Encrypted copies",Modifier.size(18.dp),tint=c.onSurfaceVariant)
                }
            }
            item {
                Column(Modifier.fillMaxWidth().background(c.surfaceContainer,RoundedCornerShape(22.dp)).padding(horizontal=15.dp)) {
                    view.files.forEachIndexed { i,file ->
                        if (i>0) HorizontalDivider(color=c.outlineVariant)
                        ReadyFileRow(file,saving,null,saved[file.id]) { choose(file,null,"") }
                    }
                }
            }
            item { Text("Add or remove encrypted files in Sift on your Mac.",style=t.bodySmall,color=c.onSurfaceVariant) }
        }
    }
}

@Composable private fun RequestCard(
    card: ReadyCard,files: List<ReadyFile>,saving: String?,saved: Map<String,SavedReady>,
    adaptive: Boolean,lead: Boolean,
    onSave: (ReadyFile,ReadyNeed)->Unit,onDone: ()->Unit,
) {
    val c=MaterialTheme.colorScheme
    val t=MaterialTheme.typography
    val layout=if (adaptive) card.layout else "quote"
    val primary=if (!adaptive) "" else card.primary.ifBlank {
        if (layout=="form") "form" else card.needs.firstOrNull()?.kind?.wire ?: "form"
    }
    val needs=if (adaptive) card.needs.sortedByDescending { it.kind.wire==primary } else card.needs
    val compact=adaptive && !lead && layout in setOf("compact","quote")
    var expanded by rememberSaveable(card.id,compact) { mutableStateOf(!compact) }
    var quoteOpen by rememberSaveable(card.id,layout) { mutableStateOf(layout=="quote" || layout=="compact") }
    val matched=needs.mapNotNull { it.match(files) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(23.dp)).background(c.surfaceContainer)
        .padding(horizontal=17.dp).padding(top=10.dp,bottom=16.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Icon(if (card.sources.first()=="Gmail") Icons.Outlined.Mail else Icons.Outlined.ChatBubbleOutline,null,
                Modifier.size(17.dp),tint=c.onSurfaceVariant)
            Text(card.attribution,style=t.labelMedium,color=c.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis,
                modifier=Modifier.weight(1f).padding(start=8.dp))
            IconButton(onDone) { Icon(Icons.Outlined.CheckCircleOutline,"Mark as done",Modifier.size(21.dp)) }
        }
        Text(card.title,style=if (compact) t.titleMedium else t.titleLarge)
        if (card.deadline.isNotEmpty()) Text(card.deadline,style=t.labelLarge,color=c.primary,modifier=Modifier.padding(top=6.dp))
        if (compact) {
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button) { expanded=!expanded },
                verticalAlignment=Alignment.CenterVertically) {
                if (!expanded && matched.isNotEmpty()) {
                    FileFan(matched)
                    Spacer(Modifier.width(10.dp))
                }
                Text(when {
                    expanded -> "Hide details"
                    needs.isEmpty() -> "View form details"
                    else -> needs.joinToString(" · ") { it.kind.title }
                },style=t.labelMedium,color=c.onSurfaceVariant,modifier=Modifier.weight(1f))
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    if (expanded) "Collapse request" else "Expand request",Modifier.size(20.dp))
            }
            if (!expanded) return@Column
        }
        if (layout=="files" || layout=="form") {
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button) { quoteOpen=!quoteOpen },
                verticalAlignment=Alignment.CenterVertically) {
                if (matched.isNotEmpty()) { FileFan(matched);Spacer(Modifier.width(10.dp)) }
                val count=needs.count { need -> need.match(files)?.let(need::fits)==true }
                Text(if (needs.isEmpty()) "Original request" else "$count of ${needs.size} files match",
                    style=t.labelMedium,color=c.onSurfaceVariant,modifier=Modifier.weight(1f))
                Icon(if (quoteOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    if (quoteOpen) "Hide original request" else "Show original request",Modifier.size(20.dp))
            }
        }
        if (quoteOpen && card.quote.isNotBlank()) Row(Modifier.height(IntrinsicSize.Min).padding(top=10.dp)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(c.outlineVariant,RoundedCornerShape(3.dp)))
            Text(card.quote,style=t.bodyMedium,color=c.onSurfaceVariant,modifier=Modifier.padding(start=11.dp))
        }
        Spacer(Modifier.height(14.dp))
        if (layout=="form") {
            FormAction(card,primary=="form")
            if (needs.isNotEmpty()) Spacer(Modifier.height(14.dp))
        }
        for (need in needs) {
            val file=need.match(files)
            HorizontalDivider(color=c.outlineVariant)
            Spacer(Modifier.height(12.dp))
            val reason=when {
                file==null -> "Add "+need.kind.title.lowercase()+" in Sift"
                need.fits(file) -> if (need.limits().isEmpty()) "Matches the requested "+need.kind.title.lowercase() else "Matches "+need.limits()
                need.canResize(file) -> "Pocket can prepare a smaller JPEG"
                else -> "Choose a different file in Sift"
            }
            Text(reason,style=t.labelLarge,color=if (file==null || !need.fits(file)) c.primary else c.onSurface)
            if (file==null || !need.fits(file)) Text(need.limits(),style=t.bodySmall,color=c.onSurfaceVariant)
            if (file!=null) {
                val key=file.id+if (need.canResize(file)) need.maxBytes.toString() else ""
                ReadyFileRow(file,saving,need,saved[key],!adaptive || primary==need.kind.wire) { onSave(file,need) }
            } else Spacer(Modifier.height(16.dp))
        }
        if (layout!="form" && card.form.isNotBlank()) FormAction(card,primary=="form")
    }
}

@Composable private fun FormAction(card: ReadyCard,primary: Boolean) {
    val c=MaterialTheme.colorScheme
    val t=MaterialTheme.typography
    val context=LocalContext.current
    if (card.needs.isEmpty() || card.status!="checked") Text(when (card.status) {
        "checked" -> "No file request on the visible page."
        "signIn" -> "Sign in to see the remaining questions."
        else -> "Open the form to check its file requirements."
    },style=t.bodySmall,color=c.onSurfaceVariant,modifier=Modifier.padding(bottom=10.dp))
    Button({
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(card.form))) }.onFailure {
            Toast.makeText(context,"Couldn’t open the form.",Toast.LENGTH_SHORT).show()
        }
    },Modifier.heightIn(min=49.dp),colors=if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()) {
        Text("Open Google Form")
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Outlined.OpenInNew,null,Modifier.size(16.dp))
    }
}

@Composable private fun FileFan(files: List<ReadyFile>) {
    val shown=files.take(3)
    Box(Modifier.width((26+13*(shown.size-1)).dp).height(34.dp)) {
        shown.forEachIndexed { i,file -> FileThumb(file,Modifier.offset(x=(13*i).dp).size(26.dp,34.dp)) }
    }
}

@Composable private fun FileThumb(file: ReadyFile,modifier: Modifier) {
    val c=MaterialTheme.colorScheme
    val picture=remember(file.id) { file.preview?.takeIf(AlbumRef::picture)?.let { bytes ->
        BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap()
    }}
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(c.surfaceContainerHighest),
        contentAlignment=Alignment.Center) {
        if (picture!=null) Image(picture,null,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
        else Icon(if (file.image) Icons.Outlined.Image else Icons.Outlined.Description,null,tint=c.onSurfaceVariant)
    }
}

@Composable private fun ReadyFileRow(file: ReadyFile,saving: String?,need: ReadyNeed?,saved: SavedReady?,primary: Boolean=true,save: () -> Unit) {
    val c=MaterialTheme.colorScheme
    val t=MaterialTheme.typography
    Row(Modifier.fillMaxWidth().padding(vertical=15.dp),verticalAlignment=Alignment.CenterVertically) {
        FileThumb(file,Modifier.size(48.dp,61.dp))
        Column(Modifier.weight(1f).padding(horizontal=10.dp)) {
            Text(file.kind.title,style=t.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
            Text(file.name,style=t.bodySmall,color=c.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(file.extension.uppercase()+" · "+size(file.bytes),style=t.labelSmall,color=c.onSurfaceVariant)
        }
        if (saving==file.id) CircularProgressIndicator(Modifier.padding(12.dp).size(21.dp),strokeWidth=2.dp)
        else if (need==null || need.fits(file) || need.canResize(file)) {
            Button(save,enabled=saving==null,modifier=Modifier.heightIn(min=48.dp)
                .semantics { contentDescription=if (saved==null) "Save "+file.kind.title else "Open "+file.kind.title },
                colors=if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                contentPadding=PaddingValues(horizontal=15.dp)) {
                Text(if (saved!=null) "Open" else if (need?.canResize(file)==true) "Fit & save" else "Save")
            }
        }
    }
}
