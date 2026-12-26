package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.ui.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

// The collection strip always owns one slot, even when it has zero height.
private const val LEADING = 1
private val kinds = listOf("All", "Photos", "Videos")

@Composable
internal fun MediaGallery(sync: SiftSync, back: () -> Unit, connect: () -> Unit, embedded: Boolean = false, open: (Uri) -> Unit) {
    val state by sync.state.collectAsStateWithLifecycle()
    val ready by sync.ready.state.collectAsStateWithLifecycle()
    var mac by rememberSaveable { mutableStateOf(state.mediaLink) }
    var text by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf("All") }
    var order by rememberSaveable { mutableStateOf(PhotoOrder.Newest) }
    var density by rememberSaveable { mutableIntStateOf(3) }
    val app = LocalContext.current.applicationContext
    val preferences = remember(app) { app.getSharedPreferences("pocket-photos", Context.MODE_PRIVATE) }
    var adaptive by remember(preferences) { mutableStateOf(preferences.getBoolean("adaptive-layout", true)) }
    var touching by remember { mutableStateOf(false) }
    val session = viewModel { PhotoSession() }
    rememberSaveable { session.clear(); true }
    var story by session::story
    var answer by session::answer
    var viewer by session::viewer
    var asking by remember { mutableStateOf<Job?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val library = rememberLazyListState()
    val results = rememberLazyListState()
    val list = if (text.isNotBlank() || story != null) results else library
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val touch = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val active = if (mac) state.mediaLink else state.allMedia && state.access != MediaAccess.None
    val video = when (kind) { "Videos" -> true; "Photos" -> false; else -> null }
    val source = if (mac) state.mac else null
    val withdrawals = if (mac) state.withdrawals else 0
    val cache = remember(mac, source, active, state.access, state.screenshotLimit, withdrawals) { GalleryThumbnails() }
    var stories by remember(cache) { mutableStateOf<List<PhotoStory>>(emptyList()) }

    // Only a single bounded slice is retained, even on a six-figure library.
    val picks = answer ?: story?.tiles
    val fixed = remember(picks, kind, order) {
        picks?.filter { video == null || (it.item.kind == "video") == video }?.arranged(order)
    }
    val query = text.trim()
    var window by remember(cache, query, video, order) {
        mutableStateOf(viewer?.takeIf { it.library && fixed == null }?.window() ?: PhotoWindow())
    }
    var loadedRevision by remember(cache, query, video, order) { mutableIntStateOf(-1) }
    var loadedDays by remember(cache, video) { mutableStateOf(false) }
    var returnIndex by rememberSaveable { mutableIntStateOf(-1) }
    var loading by remember(cache, query, video, order) { mutableStateOf(true) }
    var days by remember(cache, video) { mutableStateOf<List<Pair<Long, Int>>>(emptyList()) }
    val count = fixed?.size ?: window.shelf.count
    fun tileAt(index: Int) = if (fixed != null) fixed.getOrNull(index) else window.at(index)

    fun leave() {
        asking?.cancel()
        asking = null
        answer = null
        story = null
        note = null
    }
    fun search(value: String) {
        if (order == PhotoOrder.Best && (answer != null || value.isBlank())) order = PhotoOrder.Newest
        leave()
        if (value.isNotBlank()) results.requestScrollToItem(0)
        text = value
    }
    fun ask() {
        if (query.length < 2 || asking != null) return
        focus.clearFocus()
        note = null
        val device = mac
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val found = sync.rankedGallery(device, query, video, PHOTO_MATCHES, 0, assist = true).items
                ensureActive()
                if (found.isEmpty()) note = "No closer matches. Try another detail."
                else {
                    results.requestScrollToItem(0)
                    order = PhotoOrder.Best
                    answer = found
                    touch.performHapticFeedback(HapticFeedbackType.Confirm)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { note = "Claude is unavailable. Local matches are still here." }
            finally { if (asking == coroutineContext.job) asking = null }
        }
        asking = job
        job.start()
    }
    BackHandler(viewer == null && (text.isNotEmpty() || story != null)) {
        if (answer != null || asking != null) { leave(); order = PhotoOrder.Newest } else search("")
    }
    // A viewer or a fixed selection can outlive the query which created it.
    // Revalidate just those small in-memory slices when a removal arrives.
    LaunchedEffect(mac, withdrawals) {
        if (!mac || withdrawals==0) return@LaunchedEffect
        val shown = viewer
        val frozen = picks
        if (shown!=null && !sync.stillVisible(shown.window().shelf.items) && viewer===shown) {
            viewer = null
            window = PhotoWindow()
            loadedRevision = -1
        }
        if (frozen!=null && !sync.stillVisible(frozen) && (answer ?: story?.tiles)===frozen) leave()
    }
    LaunchedEffect(active, source) {
        if (!active) { viewer = null; leave() }
    }

    val online = rememberPreviewNetwork(state.mobile)
    CompositionLocalProvider(LocalGalleryThumbnails provides cache, LocalGalleryOnline provides online) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 560.dp
            val pixels = LocalDensity.current
            val gridWidth = constraints.maxWidth
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val gap = with(pixels) { PhotoGap.roundToPx() }
            var headingHeight by remember(pixels) { mutableIntStateOf(with(pixels) { 44.dp.roundToPx() }) }
            val sections = remember(days, fixed, query, order, window.takeIf { query.isNotEmpty() }) {
                when {
                    order == PhotoOrder.Best -> emptyList()
                    fixed != null -> photoDays(fixed)
                    query.isNotEmpty() -> photoDays(window.shelf.items)
                    order == PhotoOrder.Oldest -> days.asReversed()
                    else -> days
                }
            }
            // Searches keep their exact ranking and the month overview stays dense.
            fun timelineAt(level: Int, layout: Boolean) = PhotoTimeline(
                level + if (wide) 2 else 0, count, sections, months = level >= 5,
                varied = layout && query.isEmpty() && order != PhotoOrder.Best,
            )
            val timeline = remember(wide, count, sections, density, adaptive, query.isEmpty(), order) {
                timelineAt(density, adaptive)
            }
            fun frameAt(group: PhotoTimeline.Section, row: Int) =
                group.plan.frame(row - group.row) { tileAt(group.first + it) }
            val page by remember(list, timeline) {
                derivedStateOf { timeline.start(list.firstVisibleItemIndex - LEADING) / PHOTO_PAGE }
            }
            val browsing = viewer == null
            val deviceCount = if (mac) state.media.mac else state.media.local
            LaunchedEffect(cache, video, deviceCount) {
                if (!active) return@LaunchedEffect
                try {
                    val result = sync.galleryDays(mac, video)
                    snapshotFlow { touching || library.isScrollInProgress }.first { !it }
                    days = result
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { days = emptyList() }
                loadedDays = true
            }
            // Rotation can rebuild the grid while its dialog is open. Wait for
            // the real date sections before restoring a position in the new layout.
            LaunchedEffect(returnIndex, timeline, loadedDays, browsing) {
                if (!browsing || returnIndex < 0 || count == 0) return@LaunchedEffect
                if (query.isEmpty() && fixed == null && !loadedDays) return@LaunchedEffect
                val index = returnIndex.coerceAtMost(count - 1)
                val row = timeline.rowOf(index)
                val group = timeline.group(row)
                val frame = frameAt(group, row)
                val cut = frame.cuts[index - group.first - frame.start]
                val layout = list.layoutInfo
                val height = mosaicHeight(layout.viewportSize.width, gap, frame.height)
                val visible = layout.visibleItemsInfo.firstOrNull { it.index == LEADING + row }
                // A short supporting tile can be offscreen while its taller neighbour
                // is still visible. Closing on the same visible tile must not scroll.
                if (visible == null || !cut.visible(visible.offset + visible.size - height, height, gap,
                        layout.viewportStartOffset, layout.viewportEndOffset)) {
                    val inset = (layout.viewportEndOffset / 4).coerceAtLeast(0)
                    val heading = if (group.row == row) headingHeight else 0
                    list.requestScrollToItem(LEADING + row, heading + cut.top(height) - inset)
                }
                returnIndex = -1
            }
            val first = maxOf(0, (page - 1) * PHOTO_PAGE)
            LaunchedEffect(cache, video, query, order, first, state.mediaRevision, fixed != null, browsing) {
                if (!active || !browsing || fixed != null) return@LaunchedEffect
                if (loadedRevision == state.mediaRevision &&
                    (window.first == first || window.shelf.items.size == window.shelf.count)) return@LaunchedEffect
                loading = true
                if (query.isNotEmpty() && window.shelf.count == 0) delay(140)
                // A long thumb drag issues only the last useful reads. Pages overlap
                // on each side, so an ordinary fling has pictures ready to enter.
                if (list.isScrollInProgress && window.at(timeline.start(list.firstVisibleItemIndex - LEADING)) == null) delay(45)
                try {
                    val revision = state.mediaRevision
                    val next = sync.photoWindow(mac, query, video, order, first)
                    ensureActive()
                    // Keep paging through a drag, but hold back in-place rating and
                    // catalog updates until the finger has lifted and motion stops.
                    if (window.shelf.items.isNotEmpty()) {
                        val refresh = window.first == next.first
                        snapshotFlow {
                            if (refresh) touching || list.isScrollInProgress else touching && !list.isScrollInProgress
                        }.first { !it }
                    }
                    window = next
                    loadedRevision = revision
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { sync.problem("Couldn’t read the library. Sync again to retry.") }
                finally { loading = false }
            }
            LaunchedEffect(ready.collections, cache, state.mediaRevision, query.isEmpty(), fixed == null) {
                if (!active || ready.collections.isEmpty()) { stories = emptyList(); return@LaunchedEffect }
                if (query.isNotEmpty() || fixed != null) return@LaunchedEffect
                if (stories.isNotEmpty()) delay(900)
                val next = sync.photoStories(mac, ready.collections)
                snapshotFlow { touching || list.isScrollInProgress || viewer != null }.first { !it }
                fun covers(value: List<PhotoStory>) = value.map { s ->
                    s.plan to s.tiles.map { Triple(it.item.id, it.saved, it.item.cover to it.item.shape) }
                }
                if (covers(next) != covers(stories)) stories = next
            }
            LaunchedEffect(story?.plan?.id, cache) {
                val chosen = story ?: return@LaunchedEffect
                try {
                    val all = sync.storyTiles(mac, chosen.plan, 120)
                    snapshotFlow { touching || results.isScrollInProgress || viewer != null }.first { !it }
                    if (all.isNotEmpty() && story?.plan?.id == chosen.plan.id) story = chosen.copy(tiles = all)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* The cover matches are still available. */ }
            }

            fun resize(step: Int, point: Offset? = null, size: IntSize = IntSize.Zero, layout: Boolean = adaptive) {
                val next = (density + step).coerceIn(2, 5)
                if (next == density && layout == adaptive) return
                val info = list.layoutInfo
                val width = if (size.width > 0) size.width else info.viewportSize.width
                val hit = point?.let { p -> info.visibleItemsInfo.firstOrNull { p.y >= it.offset && p.y < it.offset + it.size } }
                    ?: info.visibleItemsInfo.firstOrNull()
                if (hit != null && hit.index >= LEADING && timeline.rows > 0 && width > 0) {
                    val row = (hit.index - LEADING).coerceAtMost(timeline.rows - 1)
                    val group = timeline.group(row)
                    val before = frameAt(group, row)
                    val height = mosaicHeight(width, gap, before.height)
                    val heading = (hit.size - height).coerceAtLeast(0)
                    val x = point?.let { if (rtl) width - it.x else it.x } ?: 0f
                    val y = point?.y ?: maxOf(0f, hit.offset + heading.toFloat())
                    val localY = y - hit.offset - heading
                    val index = before.itemAt(x / (width + gap), localY / height)
                    val original = before.cuts[index - before.start]
                    val relative = original.relativeY(localY, height, gap)
                    val anchor = group.first + index
                    val after = timelineAt(next, layout)
                    val newRow = after.rowOf(anchor)
                    val section = after.group(newRow)
                    val frame = frameAt(section, newRow)
                    val cut = frame.cuts[anchor - section.first - frame.start]
                    val newHeight = mosaicHeight(width, gap, frame.height)
                    val inset = if (section.row == newRow) headingHeight else 0
                    val offset = if (point == null && hit.offset + heading >= 0 && section.row == newRow)
                        hit.offset else (y - inset - cut.pixelY(relative, newHeight, gap)).roundToInt()
                    list.requestScrollToItem(LEADING + newRow, -offset)
                }
                density = next
                if (adaptive != layout) {
                    adaptive = layout
                    preferences.edit().putBoolean("adaptive-layout", layout).apply()
                    touch.performHapticFeedback(if (layout) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                } else touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
            }
            fun show(index: Int, id: String) {
                val tiles = fixed ?: window.shelf.items
                val at = tiles.pressedIndex(index, id, if (fixed == null) window.first else 0) ?: return
                focus.clearFocus()
                touch.performHapticFeedback(HapticFeedbackType.ContextClick)
                val device = mac
                val sort = order
                viewer = if (fixed != null) OpenPhotos(tiles, 0, tiles.size, at, library = true)
                else OpenPhotos(tiles, window.first, count, at, library = true) {
                    sync.photoWindow(device, query, video, sort, it)
                }
            }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (story != null || !embedded) IconButton({
                        if (story != null) { leave(); order = PhotoOrder.Newest } else back()
                    }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, if (story != null) "Back to library" else "Back")
                    }
                    if (story != null) {
                        Text(story?.plan?.title.orEmpty(), Modifier.weight(1f), style = t.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        PhotoSource(mac, state) {
                            leave()
                            order = PhotoOrder.Newest
                            focus.clearFocus()
                            library.requestScrollToItem(0)
                            results.requestScrollToItem(0)
                            mac = it
                        }
                        PhotoSearch(text, Modifier.padding(start = 4.dp).weight(1f)) { search(it) }
                    }
                    GalleryOptions(sync, state, mac, active, connect, kind, order, query.isNotEmpty(), density,
                        adaptive = adaptive, changeLayout = { resize(0, layout = it) },
                        changeKind = {
                            asking?.cancel()
                            asking = null
                            answer = null
                            note = null
                            kind = it
                            list.requestScrollToItem(0)
                        }, changeOrder = { order = it; list.requestScrollToItem(0) }, resize = { resize(it) })
                }
                if (active && query.length >= 2) AskClaude(asking != null, answer != null, note, { ask() }) {
                    leave()
                    order = PhotoOrder.Newest
                    results.requestScrollToItem(0)
                }
                if (active && ((mac && state.media.pending > 0) || state.problem != null)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 36.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(state.problem ?: (when {
                            state.busy -> "Saving originals"
                            state.mediaWaiting -> "Waiting for Wi-Fi or your Mac"
                            else -> "Queued for sync"
                        } + " · " + photoNumber(state.media.pending)), Modifier.weight(1f),
                            style = t.bodySmall, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (state.media.bulk) TextButton({ sync.saveAllOriginals(false) }) { Text("Stop") }
                    }
                }
                when {
                    !active -> PhotoWelcome(mac, state, sync, connect, Modifier.weight(1f))
                    count == 0 -> EmptyPhotos(mac, loading && fixed == null, query.isNotEmpty() || kind != "All" || fixed != null,
                        state.busy, Modifier.weight(1f), { search(""); kind = "All" }) { sync.start() }
                    else -> Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(Modifier.fillMaxSize().testTag("photo-library")
                            .galleryMotion(browsing && (list.isScrollInProgress || touching))
                            .pinchGridAt(contact = { touching = it }) { step, point, size -> resize(step, point, size) },
                            state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                            item("collections") {
                                if (stories.isNotEmpty() && fixed == null && query.isEmpty() && kind == "All") {
                                    StoryDeck(stories, sync, show = {
                                        focus.clearFocus()
                                        order = PhotoOrder.Newest
                                        results.requestScrollToItem(0)
                                        story = it
                                    }) { group, tile ->
                                        focus.clearFocus()
                                        viewer = OpenPhotos(group.tiles, 0, group.tiles.size,
                                            group.tiles.indexOf(tile).coerceAtLeast(0), library = false)
                                    }
                                } else Spacer(Modifier.fillMaxWidth().height(1.dp))
                            }
                            items(timeline.rows, key = { it }, contentType = { row ->
                                if (timeline.group(row).row == row) "date" else "row"
                            }) { row ->
                                val group = timeline.group(row)
                                if (group.row == row) {
                                    val stamp = group.stamp
                                    val title = when {
                                        stamp != null -> remember(stamp, timeline.months) { photoHeading(stamp, timeline.months) }
                                        order == PhotoOrder.Best -> "Matches"
                                        else -> photoMonth(tileAt(group.first)?.item?.date ?: 0L)
                                    }
                                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).onSizeChanged { headingHeight = it.height }
                                        .padding(horizontal = 16.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(title, Modifier.weight(1f).semantics { heading() }, style = t.titleLarge,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val amount = group.plan.count
                                        Text(photoNumber(amount) + if (amount == 1) " item" else " items",
                                            style = t.bodySmall, color = c.onSurfaceVariant)
                                    }
                                }
                                val frame = remember(group, row, fixed, window) { frameAt(group, row) }
                                MosaicRow(frame, { tileAt(it + group.first) }, sync, gridWidth) { index, id ->
                                    show(index + group.first, id)
                                }
                            }
                        }
                        PhotoScrubber(list, timeline.rows, LEADING) { row ->
                            val group = timeline.group(row)
                            val stamp = group.stamp ?: tileAt(timeline.start(row))?.item?.date
                            if (stamp != null) photoHeading(stamp, timeline.months)
                            else photoNumber(timeline.start(row) + 1) + " / " + photoNumber(count)
                        }
                    }
                }
            }
            if (active) viewer?.let { shown ->
                PhotoViewer(shown, sync, {
                    if (shown.library) {
                        val id = shown.tile(shown.page)?.item?.id
                        val match = fixed?.indexOfFirst { it.item.id == id } ?: -1
                        val at = if (match >= 0) match else shown.position
                        if (fixed == null && (count == 0 || window.at(at)?.item?.id != id)) {
                            window = shown.window()
                            loadedRevision = -1
                        }
                        returnIndex = at
                    }
                    viewer = null
                }, open)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GalleryOptions(
    sync: SiftSync, state: SyncState, mac: Boolean, active: Boolean, connect: () -> Unit,
    kind: String, order: PhotoOrder, searching: Boolean, density: Int,
    adaptive: Boolean, changeLayout: (Boolean) -> Unit,
    changeKind: (String) -> Unit, changeOrder: (PhotoOrder) -> Unit, resize: (Int) -> Unit,
) {
    var shown by remember { mutableStateOf(false) }
    val access = rememberPhotoAccess(sync, state) { sync.problem("Photo access is off. Allow it in Android settings.") }
    val focus = LocalFocusManager.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    val filtered = kind != "All" || order != PhotoOrder.Newest
    IconButton({ focus.clearFocus(); shown = true }) {
        Box(contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Tune, "Library options", Modifier.size(22.dp), tint = if (filtered) c.primary else c.onSurface)
            if (state.busy) CircularProgressIndicator(Modifier.size(34.dp), strokeWidth = 2.dp)
        }
    }
    if (!shown) return
    ModalBottomSheet(onDismissRequest = { shown = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Text("Library options", style = t.titleLarge)
            if (active) {
                Spacer(Modifier.height(12.dp))
                GalleryChoices(kinds, kind) { changeKind(it) }
                val orders = if (searching) PhotoOrder.entries.toList() else PhotoOrder.entries - PhotoOrder.Best
                GalleryChoices(orders.map { it.title }, order.title) { title ->
                    changeOrder(orders.first { it.title == title })
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(adaptive, role = Role.Switch, onValueChange = changeLayout),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Adaptive layout", style = t.bodyLarge)
                        Text(if (adaptive) "Highlights get more space" else "Uniform grid",
                            style = t.bodySmall, color = c.onSurfaceVariant)
                    }
                    Switch(checked = adaptive, onCheckedChange = null)
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Photo size", Modifier.weight(1f), style = t.bodyLarge)
                    IconButton({ resize(1) }, enabled = density < 5) {
                        Icon(Icons.Outlined.Remove, "Smaller photos", Modifier.size(20.dp))
                    }
                    IconButton({ resize(-1) }, enabled = density > 2) {
                        Icon(Icons.Outlined.Add, "Larger photos", Modifier.size(20.dp))
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = c.outlineVariant)
            }
            if (state.mac != null) {
                val last = if (state.last > 0L) relativeTime(state.last) else null
                Text(listOfNotNull(last?.let { "Synced $it" },
                    if (state.screenshotLimit == 0) "Screenshots off" else "Up to ${state.screenshotLimit} screenshots")
                    .joinToString("  ·  "), style = t.bodySmall, color = c.onSurfaceVariant)
                if (!state.busy) ActionLine("Sync now", Icons.Outlined.Sync) { shown = false; sync.start() }
            }
            if (!mac && state.allMedia && state.access == MediaAccess.Selected)
                ActionLine("Choose more photos", Icons.Outlined.AddPhotoAlternate) { shown = false; access() }
            ActionLine(if (state.mac == null) "Connect Sift" else "Sync settings",
                if (state.mac == null) Icons.Outlined.LaptopMac else Icons.Outlined.Settings) { shown = false; connect() }
            if (state.media.bulk) ActionLine("Stop saving all", Icons.Outlined.Close) {
                shown = false
                sync.saveAllOriginals(false)
            }
        }
    }
}

@Composable
private fun GalleryChoices(items: List<String>, selected: String, choose: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { value ->
            FilterChip(selected = selected == value, onClick = { if (value != selected) choose(value) },
                label = { Text(value) }, leadingIcon = if (value == selected) {
                    { Icon(Icons.Outlined.Check, null, Modifier.size(16.dp)) }
                } else null)
        }
    }
}

@Composable
private fun EmptyPhotos(mac: Boolean,loading: Boolean,filtered: Boolean,busy: Boolean,modifier: Modifier,
                        clear: () -> Unit,start: () -> Unit) {
    val t = MaterialTheme.typography
    if (loading) {
        Box(modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
            CircularProgressIndicator(Modifier.size(26.dp).semantics { contentDescription="Looking for photos" },strokeWidth=2.dp)
        }
        return
    }
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp)) {
        PocketArt(if (mac) "sift" else "photo",Modifier.size(90.dp))
        Spacer(Modifier.height(14.dp))
        Text(when { filtered -> "No matches"; mac -> "Waiting for Sift"; else -> "No photos yet" },style=t.headlineMedium)
        Spacer(Modifier.height(7.dp))
        Text(when {
            filtered -> "Try a colour, a place, words in the picture or a date like “last week”."
            mac -> "Keep Sift open while the first previews arrive. Originals stay on the Mac until you save them."
            else -> "The photos and videos you allow will appear here."
        },style=t.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        if (filtered) TextButton(clear) { Text("Clear search") }
        else if (mac && !busy) TextButton(start) { Text("Sync now") }
    }
}
