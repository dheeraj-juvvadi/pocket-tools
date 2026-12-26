package dev.dheeraj.pocket.extras

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.Closeable
import java.io.File
import kotlin.math.roundToInt

private class JoinState : Closeable {
    var project by mutableStateOf<JoinedProject?>(null)
    var plan by mutableStateOf<StitchPlan?>(null)
    var seam by mutableIntStateOf(-1)
    var selected by mutableIntStateOf(0)
    var upper by mutableStateOf(false)
    fun open(next: JoinedProject) {
        val old = project
        val edits = plan
        val previous = if (old == null || edits == null) emptyMap() else old.images.zipWithNext()
            .mapIndexed { n, (a,b) -> (a.photo to b.photo) to edits.seams[n] }.toMap()
        project = next
        var updated = next.initial
        if (old?.initial?.width == updated.width) {
            next.images.zipWithNext().forEachIndexed { i, (a,b) ->
                val entry = previous[a.photo to b.photo] ?: return@forEachIndexed
                if (!entry.matched) updated = updated.adjust(i,true,entry.end).adjust(i,false,entry.start)
            }
        }
        plan = updated
        selected = selected.coerceIn(0, next.images.lastIndex)
        seam = -1
    }
    override fun close() { project?.images?.forEach { it.photo.close() } }
}

@Composable
internal fun StitchScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { JoinState() }
    val project = state.project
    val plan = state.plan
    val picker = rememberPhotoPicker(session, true) { uris ->
        session.load("Matching screenshots") {
            val photos = project?.images?.map { it.photo }.orEmpty().toMutableList()
            if (photos.size + uris.size > 20) throw ToolException("Join up to 20 images at once.")
            session.importPhotos(uris, this, false, photos)
            val next = ScreenshotJoin.open(photos, ::check)
            check()
            state.open(next)
        }
    }
    val empty: (@Composable () -> Unit)? = if (project == null) ({
        Column(Modifier.fillMaxSize()) {
            EmptyTool(Subject.Join, "Turn overlapping screenshots into one long image. Check each join before saving.", session) {
                PhotoPickerActions(picker, "Choose images")
            }
        }
    }) else null
    ToolStages(entry, session, delivery, onBack, empty) {
        if (project == null || plan == null) return@ToolStages
        val touch = LocalHapticFeedback.current
        fun tick() = touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
        if (state.seam in plan.seams.indices) {
            androidx.activity.compose.BackHandler { state.seam = -1 }
            EditJoin(state, project, plan)
        } else {
            val photos = project.images
            fun reorder(to: Int?) {
                val position = state.selected
                val changed = photos.toMutableList()
                val item = changed.removeAt(position)
                if (to != null) {
                    changed.add(to, item)
                    state.selected = to
                }
                tick()
                session.load("Matching joins") {
                    val updated = ScreenshotJoin.order(changed, plan.width, ::check)
                    check()
                    state.open(updated)
                    if (to == null) item.photo.close()
                }
            }
            val outputSize = plan.output((Runtime.getRuntime().maxMemory() / 13).coerceIn(4_000_000L, 17_000_000L))
            ToolFrame(entry.title, onBack,
                action = { IconButton(picker.gallery, enabled = photos.size < 20) { Icon(Icons.Outlined.Add, "Add screenshot") } },
                rail = {
                    session.problem?.let { Problem(it) }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val current = state.selected
                        Column(Modifier.weight(1f)) {
                            Text("Image " + (current + 1) + " of " + photos.size, style = MaterialTheme.typography.titleSmall)
                            Text(outputSize.width.toString() + " × " + outputSize.height + " px", style = ExtraType.small, color = quiet)
                        }
                        IconButton({ reorder(current - 1) }, enabled = current > 0) { Icon(Icons.Outlined.ArrowUpward, "Move earlier") }
                        IconButton({ reorder(current + 1) }, enabled = current < photos.lastIndex) { Icon(Icons.Outlined.ArrowDownward, "Move later") }
                        IconButton({ reorder(null) }, enabled = photos.size > 1) { Icon(Icons.Outlined.DeleteOutline, "Remove selected image") }
                    }
                    PrimaryButton(if (photos.size > 1) "Preview long image" else "Add a second image", {
                        if (photos.size == 1) picker.gallery()
                        else session.produce("Joining screenshots") { folder ->
                            val result = ScreenshotJoin.save(photos, plan, File(folder, "Long screenshot.png"), ::check)
                            Output(listOf(result), note = "Review each join before sharing. Your original screenshots are unchanged.")
                        }
                    }, Modifier.fillMaxWidth())
                }) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Gutter, vertical = 8.dp)) {
                    item {
                        val aligned = plan.seams.count { it.matched }
                        Text(when {
                            photos.size < 2 -> "Choose another image to start a join."
                            aligned == plan.seams.size -> "Overlaps found. Tap a join to fine-tune it."
                            aligned == 0 -> "Tap each join to trim any repeated content."
                            else -> "Review the joins marked Check."
                        }, style = ExtraType.support, color = quiet, modifier = Modifier.padding(bottom = 16.dp))
                    }
                    itemsIndexed(photos, key = { _,p -> p.photo.file.path }) { index, photo ->
                        val selected = index == state.selected
                        val accent = MaterialTheme.colorScheme.primary
                        val shape = RoundedCornerShape(14.dp)
                        val cut = plan.cuts[index]
                        val h = plan.heights[index]
                        val tile = remember(photo) { photo.small.asImageBitmap() }
                        Box(Modifier.fillMaxWidth()
                            .height((332.dp * (cut.height / plan.width.toFloat())).coerceIn(76.dp, 222.dp)).clip(shape)
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .then(if (selected) Modifier.border(2.dp, accent, shape) else Modifier)
                            .clickable { state.selected = index; tick() }
                            .semantics { contentDescription = "Image " + (index + 1); this.selected = selected },
                            contentAlignment = Alignment.Center) {
                            Canvas(Modifier.matchParentSize()) {
                                val from = (cut.top.toFloat() / h * tile.height).roundToInt().coerceIn(0, tile.height - 1)
                                val to = (cut.bottom.toFloat() / h * tile.height).roundToInt().coerceIn(from + 1, tile.height)
                                val scale = minOf(size.width / tile.width, size.height / (to - from))
                                val w = (tile.width * scale).roundToInt().coerceAtLeast(1)
                                val th = ((to - from) * scale).roundToInt().coerceAtLeast(1)
                                drawImage(tile, IntOffset(0, from), IntSize(tile.width, to - from),
                                    IntOffset(((size.width - w)/2).roundToInt(), ((size.height-th)/2).roundToInt()),
                                    IntSize(w, th), filterQuality = FilterQuality.Medium)
                            }
                            OrderMark(index + 1, selected, Modifier.align(Alignment.TopStart).padding(10.dp))
                        }
                        if (index < photos.lastIndex) {
                            val seam = plan.seams[index]
                            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(TileShape)
                                .clickable(role = Role.Button) { state.seam = index; tick() },
                                horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically) {
                                HorizontalDivider(Modifier.weight(1f))
                                Icon(Icons.Outlined.ContentCut, null, Modifier.size(17.dp), tint = accent)
                                val hint = if (seam.matched) "Matched" else if (seam.total > 0) "Trimmed" else "Check"
                                Text(hint + "  ·  " + seam.total + " px", style = MaterialTheme.typography.labelLarge, color = accent)
                                HorizontalDivider(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditJoin(state: JoinState, project: JoinedProject, plan: StitchPlan) {
    val i = state.seam
    val above = project.images[i].small
    val below = project.images[i + 1].small
    val a = remember(above) { above.asImageBitmap() }
    val b = remember(below) { below.asImageBitmap() }
    val touch = LocalHapticFeedback.current
    val accent = MaterialTheme.colorScheme.primary
    val seam = plan.seams[i]
    val current = if (state.upper) seam.end else seam.start
    val limit = plan.limit(i, state.upper)
    val auto = project.initial.seams[i]
    fun change(value: Int, top: Boolean = state.upper) {
        val active = state.plan ?: return
        val old = if (top) active.seams[i].end else active.seams[i].start
        val next = value.coerceIn(0, active.limit(i, top))
        if (old == next) return
        if (next / 24 != old / 24 || next == 0 || next == limit || kotlin.math.abs(next - old) == 1)
            touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
        state.plan = active.adjust(i, top, next)
    }
    ToolFrame("Join " + (i+1) + " of " + plan.seams.size, { state.seam = -1 },
        action = {
            TextButton({
                state.plan = plan.adjust(i,true,auto.end).adjust(i,false,auto.start)
                touch.performHapticFeedback(HapticFeedbackType.Confirm)
            }) { Text(if (auto.matched) "Auto" else "Reset") }
        }, rail = {
            Segmented(listOf(true to "Upper image", false to "Lower image"), state.upper, { state.upper = it })
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ change(current - 1) }, enabled = current > 0) { Icon(Icons.Outlined.Remove, "Keep one more row") }
                Slider(current.toFloat(), { change(it.roundToInt()) }, Modifier.weight(1f), valueRange = 0f..limit.coerceAtLeast(1).toFloat(),
                    enabled = limit > 0)
                IconButton({ change(current + 1) }, enabled = current < limit) { Icon(Icons.Outlined.Add, "Trim one more row") }
                Text(current.toString() + " px", Modifier.widthIn(min = 59.dp), style = ExtraType.support, textAlign = TextAlign.End)
            }
            Actions(secondary = { QuietButton("No trim", { state.plan = plan.adjust(i,true,0).adjust(i,false,0) }) },
                primary = { PrimaryButton("Done", { state.seam = -1 }) })
        }) {
        Text("Drag either image to line it up at the seam.", Modifier.padding(horizontal = Gutter, vertical = 9.dp),
            style = ExtraType.support, color = quiet)
        Canvas(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp).clip(TileShape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .pointerInput(project,i) {
                var cursor = 0f
                detectVerticalDragGestures(onDragStart = { point ->
                    state.upper = point.y < size.height / 2
                    val live = state.plan!!.seams[i]
                    cursor = if (state.upper) live.end.toFloat() else live.start.toFloat()
                }) { event, delta ->
                    event.consume()
                    cursor = (cursor + delta * plan.width / size.width * (if (state.upper) 1f else -1f))
                        .coerceIn(0f, state.plan!!.limit(i,state.upper).toFloat())
                    change(cursor.roundToInt(), state.upper)
                }
            }) {
            val mid = size.height * .5f
            val scale = size.width / plan.width
            fun paint(img: ImageBitmap, n: Int, offset: Float) {
                val height = (plan.heights[n] * scale).roundToInt()
                drawImage(img, dstOffset = IntOffset(0,offset.roundToInt()),
                    dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1),height.coerceAtLeast(1)), filterQuality = FilterQuality.Medium)
            }
            clipRect(bottom = mid) { paint(a,i,mid-(plan.heights[i] - seam.end)*scale) }
            clipRect(top = mid) { paint(b,i+1,mid-seam.start*scale) }
            drawLine(accent, Offset(0f,mid), Offset(size.width,mid), 1.25.dp.toPx())
            drawCircle(accent, 6.dp.toPx(), Offset(0f,mid))
            drawCircle(accent, 6.dp.toPx(), Offset(size.width,mid))
        }
    }
}
