package dev.dheeraj.pocket.sync

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.ToolButton
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

internal fun photoNumber(n: Int): String = NumberFormat.getIntegerInstance().format(n)
private fun stamp(value: Long,pattern: String) = if (value<=0) "Undated" else
    Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern,Locale.getDefault()))
internal fun photoDate(value: Long) = stamp(value,"d MMM yyyy")
internal fun photoMoment(value: Long) = stamp(value,"d MMM yyyy  ·  h:mm a")
internal fun photoMonth(value: Long) = stamp(value,"MMM yyyy")

internal enum class PhotoOrder(val title: String) { Newest("Newest"), Oldest("Oldest"), Best("Best match") }

internal fun List<MediaTile>.arranged(order: PhotoOrder) = when (order) {
    PhotoOrder.Newest -> sortedByDescending { it.item.date }
    PhotoOrder.Oldest -> sortedBy { it.item.date }
    PhotoOrder.Best -> this
}

internal class PhotoWindow(val shelf: MediaShelf=MediaShelf(),val first: Int=0) {
    fun at(index: Int) = shelf.items.getOrNull(index - first)
}

/** A sync can insert items between pointer down and release. Resolve only
 * inside the current bounded page, never open the new occupant of that slot. */
internal fun List<MediaTile>.pressedIndex(index: Int, id: String, first: Int): Int? {
    if (getOrNull(index - first)?.item?.id == id) return index
    val match = indexOfFirst { it.item.id == id }
    return if (match < 0) null else first + match
}

internal const val PHOTO_PAGE = 48
private const val WINDOW = PHOTO_PAGE*3
internal const val PHOTO_MATCHES = 240

/** The full library pages in date order from the catalog. A search dates its
 * strongest matches, so a weak one from yesterday can't push out a strong one. */
internal suspend fun SiftSync.photoWindow(mac: Boolean,text: String,video: Boolean?,order: PhotoOrder,position: Int): PhotoWindow {
    if (text.isNotBlank()) {
        if (order==PhotoOrder.Best) return PhotoWindow(rankedGallery(mac,text,video,WINDOW,position),position)
        val found = rankedGallery(mac,text,video,PHOTO_MATCHES,0)
        return PhotoWindow(found.copy(items=found.items.arranged(order),count=found.items.size))
    }
    if (order!=PhotoOrder.Oldest) return PhotoWindow(gallery(mac,"",video,WINDOW,position),position)
    val total = gallery(mac,"",video,1).count
    val first = position.coerceAtMost(maxOf(0,total-1))
    val size = minOf(WINDOW,total-first)
    if (size<=0) return PhotoWindow()
    val page = gallery(mac,"",video,size,total-first-size)
    return PhotoWindow(page.copy(items=page.items.asReversed().toList()),first)
}

@Composable
internal fun PhotoSearch(text: String,modifier: Modifier=Modifier,change: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val focus = LocalFocusManager.current
    BasicTextField(text,{ change(it.take(150)) },modifier.semantics { contentDescription="Search photos and videos" },
        singleLine=true,textStyle=t.bodyLarge.copy(color=c.onSurface),cursorBrush=SolidColor(c.primary),
        keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
        keyboardActions=KeyboardActions(onSearch={ focus.clearFocus() }),decorationBox={ input ->
            Row(Modifier.heightIn(min=48.dp).fillMaxWidth().background(c.surfaceContainer,RoundedCornerShape(24.dp))
                .padding(start=15.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search,null,Modifier.size(20.dp),tint=c.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(horizontal=10.dp)) {
                    if (text.isEmpty()) Text("Search photos",style=t.bodyMedium,color=c.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                    input()
                }
                if (text.isNotEmpty()) IconButton({ change("") }) { Icon(Icons.Outlined.Close,"Clear search",Modifier.size(18.dp)) }
            }
        })
}

/** The current library is explicit even on a narrow screen. */
@Composable
internal fun PhotoSource(mac: Boolean, state: SyncState, choose: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val touch = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
            .semantics { contentDescription = if (mac) "Mac library" else "This phone" }
            .clickable(role = Role.DropdownList) { menu = true }
            .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (mac) "Mac" else "Phone", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
        }
        DropdownMenu(menu, { menu = false }) {
            for (remote in listOf(false, true)) {
                val count = if (remote) state.media.mac else state.media.local
                DropdownMenuItem(
                    text = { Text((if (remote) "Mac" else "This phone") + if (count > 0) "  ·  " + photoNumber(count) else "") },
                    modifier = Modifier.semantics { selected = remote == mac },
                    leadingIcon = { Icon(if (remote) Icons.Outlined.LaptopMac else Icons.Outlined.PhoneAndroid, null) },
                    trailingIcon = { if (remote == mac) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp), tint = c.primary) },
                    onClick = {
                        menu = false
                        if (remote != mac) {
                            touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            choose(remote)
                        }
                    })
            }
        }
    }
}

@Composable
internal fun PhotoMenu(label: String,value: String,items: List<String>,choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    val touch = LocalHapticFeedback.current
    Box {
        Row(Modifier.heightIn(min=48.dp).clip(RoundedCornerShape(12.dp))
            .semantics { contentDescription=label+", "+value }
            .clickable(role=Role.DropdownList) { expanded=true }.padding(horizontal=9.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text(value,style=MaterialTheme.typography.labelMedium,color=c.onSurface,maxLines=1)
            Icon(Icons.Outlined.ExpandMore,null,Modifier.padding(start=2.dp).size(18.dp),tint=c.onSurfaceVariant)
        }
        DropdownMenu(expanded,{ expanded=false }) {
            for (item in items) DropdownMenuItem(text={ Text(item) },modifier=Modifier.semantics { selected=item==value },
                trailingIcon={ if (item==value) Icon(Icons.Outlined.Check,null,Modifier.size(18.dp),tint=c.primary) },
                onClick={
                    expanded=false
                    if (item!=value) {
                        touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        choose(item)
                    }
                })
        }
    }
}

/** Typing always stays local. Claude is asked only when this button is tapped. */
@Composable
internal fun AskClaude(asking: Boolean,answered: Boolean,note: String?,ask: () -> Unit,cancel: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    Row(Modifier.fillMaxWidth().padding(start=20.dp,end=14.dp).heightIn(min=50.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(when {
            asking -> "Claude is looking"
            answered -> "Picked by Claude"
            note!=null -> note
            else -> "Searching this device"
        },Modifier.weight(1f).padding(end=8.dp).semantics { liveRegion=LiveRegionMode.Polite },
            style=t.bodySmall,color=c.onSurfaceVariant)
        if (asking) CircularProgressIndicator(Modifier.padding(end=8.dp).size(17.dp),strokeWidth=2.dp)
        TextButton(if (asking || answered) cancel else ask) {
            Text(when { asking -> "Cancel"; answered -> "Show all matches"; else -> "Ask Claude" })
        }
    }
}

/** Phone access is requested here, where its result is visible. */
@Composable
internal fun rememberPhotoAccess(sync: SiftSync,state: SyncState,denied: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val current by rememberUpdatedState(state)
    val refused by rememberUpdatedState(denied)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        when {
            PhoneMedia(context).access==MediaAccess.None -> refused()
            current.allMedia -> sync.permissionsChanged()
            else -> sync.selectLibrary()
        }
    }
    return {
        if (PhoneMedia(context).access==MediaAccess.All) sync.selectLibrary()
        else launcher.launch(PhoneMedia.permissions)
    }
}

@Composable
internal fun PhotoWelcome(mac: Boolean,state: SyncState,sync: SiftSync,connect: () -> Unit,modifier: Modifier=Modifier) {
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val access = rememberPhotoAccess(sync,state) { denied=true }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=24.dp,vertical=28.dp)) {
        PocketArt(if (mac) "sift" else "photo",Modifier.size(104.dp))
        Spacer(Modifier.height(16.dp))
        Text(if (mac) "Bring your Mac along" else "Your photos, right here",style=t.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(if (mac) "Pair with Sift to browse and search your Mac’s photos and videos."
            else "Allow everything, or pick only the photos and videos you want in Pocket.",
            style=t.bodyMedium,color=c.onSurfaceVariant)
        // Choosing the library also changes what an existing Sift link shares.
        if (!mac && state.mac!=null) Text("Your choice also syncs to "+state.mac+
            if (state.folder!=null && !state.allMedia) ", replacing "+state.folder+"." else ".",
            Modifier.padding(top=8.dp),style=t.bodyMedium,color=c.onSurfaceVariant)
        if (!mac && denied) Text("Photo access is off. You can allow it in Android settings.",
            Modifier.padding(top=12.dp),style=t.bodyMedium,color=c.error)
        Spacer(Modifier.height(22.dp))
        if (mac) ToolButton("Connect Sift",Icons.Outlined.LaptopMac,connect)
        else {
            ToolButton("Choose photos",Icons.Outlined.PhotoLibrary,access)
            if (denied) TextButton({
                runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package",context.packageName,null))) }
            }) { Text("Android settings") }
        }
    }
}

/** The thumb remains the only hit target. Gestures elsewhere, including on
 * the rightmost photo, are still handled by the gallery. */
@Composable
internal fun BoxScope.PhotoScrubber(list: LazyListState, rows: Int, offset: Int) =
    PhotoScrubber(list, rows, offset) { "" }

@Composable
internal fun BoxScope.PhotoScrubber(list: LazyListState, rows: Int, offset: Int, label: (Int) -> String) {
    if (rows < 24) return
    val c = MaterialTheme.colorScheme
    var dragging by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(0f) }
    val total by rememberUpdatedState(rows)
    fun position(): Float {
        if (!list.canScrollBackward) return 0f
        if (!list.canScrollForward) return 1f
        return ((list.firstVisibleItemIndex - offset).toFloat() / (total - 1)).coerceIn(0f, 1f)
    }
    fun seek(value: Float) {
        fraction = value.coerceIn(0f, 1f)
        val row = (fraction * (total - 1)).roundToInt()
        list.requestScrollToItem(if (row == 0) 0 else offset + row)
    }
    LaunchedEffect(list.isScrollInProgress, dragging) {
        if (list.isScrollInProgress || dragging) visible = true
        else { delay(1250); visible = false }
    }
    AnimatedVisibility(visible, Modifier.align(Alignment.CenterEnd),
        enter = fadeIn(tween(100)), exit = fadeOut(tween(150))) {
        BoxWithConstraints(Modifier.fillMaxHeight().padding(vertical = 6.dp)) {
            val travel = (constraints.maxHeight - with(LocalDensity.current) { 52.dp.roundToPx() }).coerceAtLeast(1)
            Row(Modifier.offset { IntOffset(0, (travel * if (dragging) fraction else position()).roundToInt()) }
                .height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                if (dragging) {
                    val title = label((fraction * (rows - 1)).roundToInt())
                    if (title.isNotBlank()) Text(title, Modifier.background(c.inverseSurface, CircleShape)
                        .padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                        color = c.inverseOnSurface, maxLines = 1)
                }
                Box(Modifier.size(48.dp, 52.dp).semantics {
                    contentDescription = "Scroll through dates"
                    progressBarRangeInfo = ProgressBarRangeInfo(position(), 0f..1f)
                    setProgress { seek(it); true }
                }.pointerInput(travel) {
                    detectVerticalDragGestures(onDragStart = {
                        fraction = position()
                        dragging = true
                    }, onDragEnd = { dragging = false }, onDragCancel = { dragging = false }) { change, delta ->
                        change.consume()
                        seek(fraction + delta / travel)
                    }
                }, contentAlignment = Alignment.CenterEnd) {
                    Box(Modifier.padding(end = 4.dp).width(if (dragging) 12.dp else 7.dp).height(42.dp)
                        .background(c.primary, CircleShape).border(1.dp, c.background.copy(alpha = .55f), CircleShape))
                }
            }
        }
    }
}
