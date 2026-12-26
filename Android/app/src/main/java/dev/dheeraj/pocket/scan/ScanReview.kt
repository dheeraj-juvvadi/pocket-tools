package dev.dheeraj.pocket.scan

import android.animation.ValueAnimator
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FilterBAndW
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.TextSnippet
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.Header as ScanHeader
import kotlinx.coroutines.flow.drop
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class ScannerPanel { Review, Inspect, Crop, Finish, Export, Add, Discard, Remove, Camera, Auto }

@Composable
internal fun ScanReview(model: ScannerModel, wide: Boolean, back: () -> Unit, open: (ScannerPanel) -> Unit) {
    val book = model.book
    val page = book.current ?: return
    val ids = remember(book.pages) { book.pages.map { it.key } }
    val storage = model.storage
    val motion = ValueAnimator.areAnimatorsEnabled()
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        // A lazy pager can query its old key function while a new page count is being
        // applied. Keep both attached to the same immutable ordering, and create the
        // new pager at the selected page after inserts, removals, reorders and undo.
        key(ids) {
            val pager = rememberPagerState(initialPage = book.selected, pageCount = { ids.size })
            var requested by remember(pager) { mutableIntStateOf(-1) }
            LaunchedEffect(pager, book.selected) {
                if (pager.currentPage != book.selected || abs(pager.currentPageOffsetFraction) > .001f) {
                    // A second tap can interrupt a jump. Ignore intermediate settle events
                    // and keep the selected document tied to the last requested thumbnail.
                    requested = book.selected
                    try {
                        if (motion && abs(pager.currentPage - book.selected) <= 2) {
                            pager.animateScrollToPage(book.selected, animationSpec = tween(190, easing = ScanEase))
                        } else pager.scrollToPage(book.selected)
                    } finally {
                        if (requested == book.selected) requested = -1
                    }
                }
            }
            LaunchedEffect(pager) {
                snapshotFlow { pager.settledPage }.drop(1).collect { index ->
                    if (requested < 0 && model.book.pages.getOrNull(index)?.key == ids.getOrNull(index)) {
                        model.select(index)
                    }
                }
            }
            HorizontalPager(
                state = pager, modifier = modifier, pageSpacing = 10.dp,
                contentPadding = PaddingValues(horizontal = if (ids.size == 1) 16.dp else 28.dp)
            ) { index ->
                val item = book.pages.getOrNull(index) ?: return@HorizontalPager
                PageImage(
                    storage, item, 1280, Modifier.fillMaxSize().padding(horizontal = 5.dp, vertical = 12.dp)
                        .graphicsLayer {
                            // Swipe distance drives the neighbouring page directly. The page
                            // always lands flat, so the crop itself can be judged accurately.
                            if (motion) {
                                val delta = pager.getOffsetDistanceInPages(index).coerceIn(-1f, 1f)
                                rotationZ = 2.4f * delta
                                scaleX = 1f - .065f * abs(delta)
                                scaleY = scaleX
                            }
                        }
                        .semantics { contentDescription = "Page ${index + 1}" }
                        .clickable(onClickLabel = "View full size") {
                            model.select(index)
                            open(ScannerPanel.Inspect)
                        }
                ) { image -> PaperPreview(image, Modifier.scanEntrance(tilt = -1.4f)) }
            }
        }
    }
    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(
            modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (ids.size > 1) PageRail(model, book, storage, ids)
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(24.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                EditTool("Crop", Icons.Outlined.Crop, Modifier.weight(1f), page.crop != Crop.Full) {
                    open(ScannerPanel.Crop)
                }
                EditTool("Rotate", Icons.AutoMirrored.Outlined.RotateRight, Modifier.weight(1f)) { model.change(page.rotate()) }
                EditTool(
                    if (page.finish == Finish.Original) "Enhance" else page.finish.title,
                    Icons.Outlined.FilterBAndW, Modifier.weight(1f), page.finish != Finish.Original
                ) { open(ScannerPanel.Finish) }
                EditTool("Text", Icons.AutoMirrored.Outlined.TextSnippet, Modifier.weight(1f)) { model.readText(page) }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ScanButton(
                    "Add pages", Icons.Outlined.Add, { open(ScannerPanel.Add) },
                    Modifier.weight(1f), enabled = book.remaining > 0
                )
                ScanButton(
                    "Save PDF", Icons.Outlined.FileDownload, { open(ScannerPanel.Export) },
                    Modifier.weight(1f), primary = true
                )
            }
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ScanHeader("Page ${book.selected + 1} of ${book.pages.size}", back) {
            if (model.canUndo) IconButton(onClick = model::undo) {
                Icon(Icons.AutoMirrored.Outlined.Undo, "Undo")
            }
            PageMenu(model) { open(ScannerPanel.Remove) }
        }
        if (wide) {
            Row(Modifier.weight(1f).widthIn(max = 1200.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                preview(Modifier.weight(1.22f).fillMaxHeight())
                controls(Modifier.weight(1f).verticalScroll(rememberScrollState()))
            }
        } else {
            preview(Modifier.weight(1f).fillMaxWidth())
            controls(Modifier.widthIn(max = 540.dp).fillMaxWidth().verticalScroll(rememberScrollState()))
        }
    }
}

@Composable
private fun PageMenu(model: ScannerModel, remove: () -> Unit) {
    var show by remember { mutableStateOf(false) }
    val index = model.book.selected
    Box {
        IconButton(onClick = { show = true }) { Icon(Icons.Outlined.MoreHoriz, "Page options") }
        DropdownMenu(expanded = show, onDismissRequest = { show = false }) {
            if (model.book.pages.size > 1) {
                if (model.book.pages.any { it.crop == Crop.Full }) {
                    DropdownMenuItem(
                        text = { Text("Auto-crop pages") }, leadingIcon = { Icon(Icons.Outlined.CropFree, null) },
                        onClick = { show = false; model.detectPages() }
                    )
                }
                DropdownMenuItem(
                    text = { Text("Move earlier") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null) },
                    enabled = index > 0, onClick = { show = false; model.move(index, index - 1) }
                )
                DropdownMenuItem(
                    text = { Text("Move later") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowForward, null) },
                    enabled = index < model.book.pages.lastIndex,
                    onClick = { show = false; model.move(index, index + 1) }
                )
            }
            DropdownMenuItem(
                text = { Text("Duplicate") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                enabled = model.book.remaining > 0, onClick = { show = false; model.duplicate() }
            )
            DropdownMenuItem(
                text = { Text("Remove page", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                onClick = { show = false; remove() }
            )
        }
    }
}

@Composable
private fun EditTool(
    label: String, icon: ImageVector, modifier: Modifier, active: Boolean = false, action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val colour = if (active) colors.primary else colors.onSurface
    Column(
        modifier.clip(RoundedCornerShape(20.dp)).scanTap(onClick = action)
            .heightIn(min = 62.dp).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(icon, null, Modifier.size(23.dp), tint = colour)
        Text(label, color = colour, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PageRail(model: ScannerModel, book: ScanBook, storage: ScanStorage, ids: List<String>) {
    val state = rememberLazyListState()
    val feedback = LocalHapticFeedback.current
    val edge = with(LocalDensity.current) { 30.dp.toPx() }
    val maxSpeed = with(LocalDensity.current) { 420.dp.toPx() }
    var source by remember(ids) { mutableIntStateOf(-1) }
    var destination by remember(ids) { mutableIntStateOf(-1) }
    var centre by remember(ids) { mutableFloatStateOf(0f) }
    val direction by remember(ids, edge) {
        derivedStateOf {
            when {
                source < 0 -> 0
                centre < edge && state.canScrollBackward -> -1
                centre > state.layoutInfo.viewportEndOffset - edge && state.canScrollForward -> 1
                else -> 0
            }
        }
    }

    fun updateDrop() {
        val closest = state.layoutInfo.visibleItemsInfo.minByOrNull {
            abs(it.offset + it.size / 2f - centre)
        }?.index ?: return
        if (closest in ids.indices && destination != closest) {
            destination = closest
            feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
    }

    fun release() {
        source = -1
        destination = -1
        centre = 0f
    }

    // The selected item floats separately from the row, so it survives scrolling far
    // enough that its starting thumbnail has been recycled.
    LaunchedEffect(ids, direction) {
        if (direction == 0) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (source >= 0 && direction != 0) {
            val now = withFrameNanos { it }
            val seconds = ((now - last) / 1_000_000_000f).coerceAtMost(.04f)
            last = now
            if (abs(state.scrollBy(direction * seconds * maxSpeed)) < .1f) break
            updateDrop()
        }
    }
    LaunchedEffect(book.selected, ids) {
        val visible = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == book.selected }
        if (visible == null || visible.offset < 0 || visible.offset + visible.size > state.layoutInfo.viewportEndOffset) {
            state.scrollToItem((book.selected - 1).coerceAtLeast(0))
        }
    }
    Box(
        Modifier.fillMaxWidth().padding(top = 6.dp).pointerInput(ids) {
            detectDragGesturesAfterLongPress(
                onDragStart = { start ->
                    val item = state.layoutInfo.visibleItemsInfo.firstOrNull {
                        start.x >= it.offset && start.x <= it.offset + it.size
                    }
                    if (item != null && item.index in ids.indices) {
                        source = item.index
                        destination = source
                        centre = item.offset + item.size / 2f
                        feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                onDragCancel = { release() },
                onDragEnd = {
                    if (source >= 0 && destination >= 0) model.move(source, destination)
                    release()
                }
            ) { change, delta ->
                if (source >= 0) {
                    change.consume()
                    centre = (centre + delta.x).coerceIn(0f, size.width.toFloat())
                    updateDrop()
                }
            }
        }
    ) {
        LazyRow(
            state = state, modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            itemsIndexed(book.pages, key = { _, p -> p.key }) { index, page ->
                val current = index == book.selected
                val moved = when {
                    source < 0 -> 0f
                    index in (source + 1)..destination -> -1f
                    index in destination until source -> 1f
                    else -> 0f
                }
                val offset by animateFloatAsState(moved, tween(140, easing = ScanEase), label = "Move pages")
                val colors = MaterialTheme.colorScheme
                val shape = RoundedCornerShape(12.dp)
                Column(
                    Modifier.width(52.dp).graphicsLayer {
                        translationX = if (source < 0) 0f else offset * 60.dp.toPx()
                        alpha = if (source == index) 0f else 1f
                    }
                        .clip(shape).clickable(role = Role.Button) { model.select(index) }
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Page ${index + 1} of ${book.pages.size}"
                            selected = current
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction("Move earlier") { model.move(index, index - 1); true })
                                if (index < book.pages.lastIndex) add(CustomAccessibilityAction("Move later") { model.move(index, index + 1); true })
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    PageImage(
                        storage, page, 160, Modifier.size(52.dp, 60.dp)
                            .background(if (current) colors.primary.copy(alpha = .09f) else colors.surfaceContainer, shape)
                            .border(if (current) 2.dp else 1.dp, if (current) colors.primary else colors.outlineVariant, shape)
                            .padding(6.dp)
                    )
                    Text(
                        (index + 1).toString(), modifier = Modifier.padding(top = 3.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (current) colors.primary else colors.onSurfaceVariant
                    )
                }
            }
        }
        val moving = book.pages.getOrNull(source)
        if (moving != null) {
            PageImage(
                storage, moving, 160, Modifier.size(52.dp, 60.dp).clearAndSetSemantics { }
                    .graphicsLayer {
                        translationX = centre - size.width / 2
                        translationY = -6.dp.toPx()
                        rotationZ = if (destination >= source) 4f else -4f
                        scaleX = 1.06f
                        scaleY = scaleX
                    }
            )
        }
    }
}

@Composable
internal fun InspectPage(model: ScannerModel, page: ScanPage, done: () -> Unit) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    fun setScale(scale: Float) {
        zoom = scale.coerceIn(1f, 5f)
        pan = Offset.Zero
    }
    Column(Modifier.fillMaxSize()) {
        ScanHeader("Page ${model.book.selected + 1}", done) {
            IconButton(onClick = { setScale(zoom / 1.6f) }, enabled = zoom > 1f) {
                Icon(Icons.Outlined.ZoomOut, "Zoom out")
            }
            Text(
                "${(zoom * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button, onClickLabel = "Fit page") {
                        setScale(1f)
                    }.padding(vertical = 15.dp)
            )
            IconButton(onClick = { setScale(zoom * 1.6f) }, enabled = zoom < 5f) {
                Icon(Icons.Outlined.ZoomIn, "Zoom in")
            }
        }
        PageImage(
            model.storage, page, 2200, Modifier.fillMaxSize().clipToBounds().padding(6.dp)
        ) { bitmap ->
            fun transform(focus: Offset, delta: Offset, scale: Float, w: Int, h: Int) {
                val fitted = minOf(w.toFloat() / bitmap.width, h.toFloat() / bitmap.height)
                val next = (zoom * scale).coerceIn(1f, 5f)
                val anchor = focus - Offset(w / 2f, h / 2f)
                val target = (pan - anchor) * (next / zoom) + anchor + delta
                // Letterboxing does not create additional room to pan off the document.
                val dx = ((fitted * bitmap.width * next - w) / 2f).coerceAtLeast(0f)
                val dy = ((fitted * bitmap.height * next - h) / 2f).coerceAtLeast(0f)
                pan = Offset(target.x.coerceIn(-dx, dx), target.y.coerceIn(-dy, dy))
                zoom = next
            }
            Image(
                bitmap.asImageBitmap(), "Page ${model.book.selected + 1}", contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
                    .pointerInput(bitmap) {
                        detectTapGestures(onDoubleTap = { tap ->
                            if (zoom > 1f) setScale(1f)
                            else transform(tap, Offset.Zero, 2.5f, size.width, size.height)
                        })
                    }
                    .pointerInput(bitmap) {
                        detectTransformGestures { center, translation, zoomChange, _ ->
                            transform(center, translation, zoomChange, size.width, size.height)
                        }
                    }
                    .graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = pan.x
                        translationY = pan.y
                    }
            )
        }
    }
}
