package dev.dheeraj.pocket.sync

import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.intelligence.*
import dev.dheeraj.pocket.ui.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecallScreen(sync: SiftSync, back: () -> Unit, open: (Uri) -> Unit,
                          download: (String) -> Unit, settings: () -> Unit) {
    val current by sync.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var limit by rememberSaveable { mutableIntStateOf(60) }
    var results by remember { mutableStateOf(RecallResult()) }
    var selected by remember { mutableStateOf<RecallMatch?>(null) }
    var failure by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    val focus = LocalFocusManager.current
    val scroll = rememberLazyListState()
    val touch = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    LaunchedEffect(query,group,limit,current.searchVersion) {
        if (query.isNotBlank()) delay(105)
        busy = true
        try {
            results = sync.search(query,group,limit)
            failure = false
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = true }
        finally { busy = false }
    }
    LaunchedEffect(group,query) { limit = 60; scroll.scrollToItem(0) }
    fun choose(value: String?) {
        group = if (value == group) null else value
        focus.clearFocus()
        touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Header("Search captures",back) {
            IconButton(settings) { Icon(Icons.Outlined.Sync,"Photo & video sync",tint=c.onSurfaceVariant) }
        }
        BasicTextField(query,{ query = it.take(200) },Modifier.fillMaxWidth().padding(horizontal=20.dp)
            .semantics { contentDescription="Search screenshots, photos and video text" },
            singleLine=true,textStyle=t.bodyLarge.copy(color=c.onSurface),cursorBrush=SolidColor(c.primary),
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),keyboardActions=KeyboardActions(onSearch={ focus.clearFocus() }),
            decorationBox={ field ->
                Row(Modifier.fillMaxWidth().heightIn(min=56.dp).background(c.surfaceContainer,RoundedCornerShape(18.dp))
                    .padding(start=16.dp,end=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Search,null,Modifier.size(21.dp),tint=c.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(horizontal=11.dp)) {
                        if (query.isEmpty()) Text("A word, amount or place",color=c.onSurfaceVariant,style=t.bodyLarge,maxLines=1)
                        field()
                    }
                    if (query.isNotEmpty()) IconButton({ query="" }) { Icon(Icons.Outlined.Close,"Clear search",Modifier.size(19.dp)) }
                }
            })
        if (group != null) Row(Modifier.padding(horizontal=20.dp).padding(top=6.dp),verticalAlignment=Alignment.CenterVertically) {
            InputChip(selected=true,onClick={ choose(null) },label={ Text(group.orEmpty()) },
                trailingIcon={ Icon(Icons.Outlined.Close,"Clear topic",Modifier.size(16.dp)) })
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f),state=scroll,contentPadding=PaddingValues(bottom=36.dp)) {
            if (query.isBlank() && group == null && results.shelves.isNotEmpty()) {
                item(key="groups") {
                    LazyRow(contentPadding=PaddingValues(horizontal=20.dp,vertical=16.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        items(results.shelves,key={ it.name }) { shelf -> ShelfCover(shelf) { choose(shelf.name) } }
                    }
                }
            }
            if (failure || results.count == 0 || results.items.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal=22.dp,vertical=32.dp)) {
                        PocketArt("sift",Modifier.size(76.dp))
                        Spacer(Modifier.height(16.dp))
                        Text(when {
                            failure -> "Couldn’t open the index"
                            busy -> "Searching…"
                            results.count == 0 -> "Waiting for Sift"
                            else -> "No matching captures"
                        },style=t.headlineSmall)
                        Spacer(Modifier.height(7.dp))
                        Text(when {
                            failure -> "Sync again to refresh the local copy."
                            busy -> "Checking the index on this phone."
                            results.count == 0 -> "Sift sends text, labels and video timestamps. Once they arrive, you can search offline."
                            else -> "Try fewer words, a colour, or a date like last week."
                        },style=t.bodyMedium,color=c.onSurfaceVariant)
                        if (results.count == 0 || failure) TextButton({ sync.start() }) { Text("Sync now") }
                        else TextButton({ query = ""; group = null; focus.clearFocus() }) { Text("Clear filters") }
                    }
                }
            } else {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal=20.dp).padding(top=if(query.isNotBlank()) 18.dp else 4.dp,bottom=5.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(when {
                            results.close -> "Closest matches"
                            query.isNotBlank() -> "Matches"
                            group != null -> group.orEmpty()
                            else -> "Recent captures"
                        },style=t.titleLarge,modifier=Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(if (query.isBlank() && group == null) results.count.toString() + " indexed"
                            else results.items.size.toString() + (if (results.items.size >= limit) "+" else ""),
                            color=c.onSurfaceVariant,style=t.labelMedium)
                    }
                }
                items(results.items,key={ it.hash }) { row ->
                    Hit(row,query) { focus.clearFocus(); selected = row }
                }
                if (results.items.size == limit && limit < 500) item {
                    TextButton({ limit += 60 },Modifier.fillMaxWidth()) { Text("Show more") }
                }
            }
        }
    }
    selected?.let { match ->
        val detail by produceState<RecallDetail?>(null,match) { value = sync.details(match) }
        val context = LocalContext.current
        ModalBottomSheet(onDismissRequest={ selected=null },sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),containerColor=c.surface) {
            key(match.hash) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).padding(bottom=40.dp)) {
                    Text(match.title,style=t.headlineSmall,maxLines=3,overflow=TextOverflow.Ellipsis)
                    Text(subtitle(match),style=t.bodySmall,color=c.onSurfaceVariant,modifier=Modifier.padding(top=6.dp,bottom=16.dp))
                    val uri = match.uri
                    if (uri != null) {
                        FilePicture(PocketFile(uri,match.title,match.mime ?: "image/png",match.date),
                            Modifier.fillMaxWidth().height(195.dp).clip(RoundedCornerShape(18.dp)).background(c.surfaceContainer)
                                .clickable { selected=null; open(uri) },crop=false)
                        ActionLine("Open original",Icons.Outlined.Photo) { selected=null;open(uri) }
                    } else {
                        Text("Original on your Mac",color=c.onSurfaceVariant,style=t.bodyMedium)
                    }
                    val body = detail?.body.orEmpty()
                    if (body.isNotBlank()) {
                        val actions = remember(body) { RecallActions.from(body) }
                        ScreenshotActionRow(actions,{ link -> selected=null; download(link) },{},
                            context::openWebLink,context::copyValue,Modifier.padding(vertical=10.dp))
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Text("Text from Sift",style=t.titleMedium,modifier=Modifier.weight(1f))
                            TextButton({ context.copyValue(body) }) { Text("Copy all") }
                        }
                        var more by remember { mutableStateOf(false) }
                        SelectionContainer {
                            Text(if (more) body else body.take(620),style=t.bodyMedium,color=c.onSurfaceVariant)
                        }
                        if (body.length > 620) TextButton({ more = !more }) { Text(if (more) "Show less" else "Show all text") }
                    }
                    if (detail?.related?.isNotEmpty() == true) {
                        Text("More in " + match.topic,style=t.titleMedium,modifier=Modifier.padding(top=24.dp))
                        detail?.related?.forEach { related ->
                            Row(Modifier.fillMaxWidth().clickable { selected = related }.heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text(related.title,style=t.bodyMedium,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f))
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight,null,tint=c.outline)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal object RecallActions {
    private val reference = Regex("""(?i)\b(?:pnr|booking (?:ref(?:erence)?|id)|order (?:id|no)|tracking (?:id|no)|confirmation (?:code|number))\s*[:#.-]?\s*([A-Z0-9-]{5,24})\b""")
    fun from(body: String): List<ScreenshotSuggestion> {
        val booking = reference.find(body.take(16384))?.groupValues?.get(1)
            ?.takeIf { it.any(Char::isDigit) || it.all(Char::isUpperCase) }
        val amount = ReceiptValue.find(body)
        val actions = (listOfNotNull(amount?.let { ScreenshotSuggestion(ScreenshotVerb.Amount,it) }) +
            ScreenshotInsights.suggest(body).filterNot { it.verb == ScreenshotVerb.Read }).distinctBy { it.verb }
        return if (booking == null) actions else listOf(ScreenshotSuggestion(ScreenshotVerb.Reference,booking)) + actions
    }
}

@Composable
private fun ShelfCover(shelf: RecallShelf, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    Column(Modifier.width(120.dp).clip(RoundedCornerShape(18.dp)).background(c.surfaceContainer)
        .clickable(role=Role.Button,onClick=onClick).padding(horizontal=12.dp,vertical=12.dp)) {
        Box(Modifier.fillMaxWidth().height(62.dp),contentAlignment=Alignment.Center) {
            if (shelf.covers.isEmpty()) {
                Icon(when (shelf.name) {
                    "Travel" -> Icons.Outlined.Flight
                    "Code" -> Icons.Outlined.Code
                    "Receipts" -> Icons.AutoMirrored.Outlined.ReceiptLong
                    "Food","Recipes" -> Icons.Outlined.Restaurant
                    "Places" -> Icons.Outlined.Place
                    "Conversations" -> Icons.Outlined.Forum
                    else -> Icons.Outlined.Collections
                },null,Modifier.size(32.dp),tint=c.onSurfaceVariant)
            }
            shelf.covers.asReversed().forEachIndexed { i, uri ->
                val both = shelf.covers.size > 1
                FilePicture(PocketFile(uri,shelf.name,"image/png",0),Modifier.offset(x=if (!both) 0.dp else if (i==0) 13.dp else (-12).dp)
                    .size(48.dp,56.dp).graphicsLayer { rotationZ = if (!both) -5f else if(i==0) 10f else -7f }
                    .clip(RoundedCornerShape(8.dp)).border(1.dp,c.surface,RoundedCornerShape(8.dp)))
            }
        }
        Text(shelf.name,style=t.titleSmall,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.padding(top=10.dp))
        Text(shelf.count.toString(),style=t.labelMedium,color=c.onSurfaceVariant)
    }
}

private fun subtitle(hit: RecallMatch): String {
    val date = Instant.ofEpochMilli(hit.date).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMM yyyy",Locale.getDefault()))
    val clip = hit.time?.let { " · " + (it/60) + ":" + (it%60).toString().padStart(2,'0') }.orEmpty()
    return hit.topic + " · " + date + clip
}

@Composable
private fun Hit(hit: RecallMatch, query: String, action: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClick=action)
        .padding(horizontal=20.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
        val image = Modifier.size(59.dp,69.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceContainer)
        if (hit.uri != null) FilePicture(PocketFile(hit.uri,hit.title,hit.mime ?: "image/png",hit.date),image)
        else Box(image,contentAlignment=Alignment.Center) {
            Icon(if (hit.kind == "video") Icons.Outlined.Movie else Icons.Outlined.Computer,"On Mac",
                Modifier.size(26.dp),tint=c.onSurfaceVariant)
        }
        Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
            Text(hit.title,style=t.titleSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
            if (hit.preview.isNotBlank() && hit.preview != hit.title) {
                val words = remember(query) { RecallQuery(query).words }
                val preview = buildAnnotatedString {
                    append(hit.preview)
                    for (word in words) {
                        val at = hit.preview.indexOf(word,ignoreCase=true)
                        if (at>=0) addStyle(SpanStyle(background=c.primary.copy(alpha=.16f),color=c.onSurface),at,at+word.length)
                    }
                }
                Text(preview,style=t.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis,color=c.onSurfaceVariant)
            }
            Text(subtitle(hit),style=t.labelSmall,color=c.onSurfaceVariant,modifier=Modifier.padding(top=3.dp))
        }
        Icon(if (hit.starred) Icons.Outlined.Star else Icons.AutoMirrored.Outlined.KeyboardArrowRight,null,
            Modifier.size(19.dp),tint=if (hit.starred) c.primary else c.outline)
    }
}
