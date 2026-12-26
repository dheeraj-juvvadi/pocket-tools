package dev.dheeraj.pocket.scan

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.Switch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import dev.dheeraj.pocket.ui.Header as ScanHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun CropEditor(
    model: ScannerModel, page: ScanPage, wide: Boolean, done: () -> Unit
) {
    val draft = rememberSaveable(page.key) { mutableStateOf(page.crop) }
    val original = remember(page) { page.copy(crop = Crop.Full, finish = Finish.Original) }
    var candidate by remember(page) { mutableStateOf<Crop?>(null) }
    var checked by remember(page) { mutableStateOf(false) }
    var noEdges by remember { mutableStateOf(false) }
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        PageImage(model.storage, original, 1440, modifier) { image ->
            LaunchedEffect(image) {
                candidate = withContext(Dispatchers.Default) { image.findDocument() }
                checked = true
            }
            CropSurface(image, draft)
        }
    }
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Text(
                if (noEdges) "No clear edges found. Place the corners by hand." else "Drag the corners to fit your page.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ScanButton("Detect", Icons.Outlined.CropFree, {
                    noEdges = candidate == null
                    candidate?.let { draft.value = it }
                }, Modifier.weight(1f), enabled = checked)
                ScanButton("Apply", Icons.Outlined.Check, {
                    model.change(page.copy(crop = draft.value))
                    done()
                }, Modifier.weight(1f), primary = true)
            }
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ScanHeader("Adjust edges", done) {
            TextButton(onClick = { draft.value = Crop.Full; noEdges = false }) { Text("Reset") }
        }
        AdjustmentLayout(wide, preview, actions, Modifier.weight(1f).fillMaxWidth())
    }
}

private data class Fit(val origin: Offset, val width: Float, val height: Float) {
    fun position(c: Corner) = origin + Offset(c.x * width, c.y * height)
    val extent get() = IntSize(width.roundToInt(), height.roundToInt())
}

@Composable
private fun CropSurface(bitmap: Bitmap, draft: MutableState<Crop>) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val color = MaterialTheme.colorScheme.primary
    val inset = with(LocalDensity.current) { 26.dp.toPx() }
    var dimensions by remember { mutableStateOf(IntSize.Zero) }
    var dragged by remember { mutableIntStateOf(-1) }
    var focused by remember { mutableIntStateOf(-1) }
    val fit = remember(dimensions, inset, image) {
        val scale = min(
            (dimensions.width - inset * 2f) / image.width,
            (dimensions.height - inset * 2f) / image.height
        ).coerceAtLeast(0f)
        val w = scale * image.width
        val h = scale * image.height
        Fit(Offset((dimensions.width - w) / 2f, (dimensions.height - h) / 2f), w, h)
    }
    Box(Modifier.fillMaxSize().onSizeChanged { dimensions = it }) {
        if (fit.width < 1f || fit.height < 1f) return@Box
        Canvas(Modifier.fillMaxSize().pointerInput(fit) {
            detectDragGestures(
                onDragStart = { down ->
                    val points = draft.value.points
                    val nearest = points.indices.minBy { (fit.position(points[it]) - down).getDistance() }
                    if ((fit.position(points[nearest]) - down).getDistance() <= 36.dp.toPx()) dragged = nearest
                },
                onDragCancel = { dragged = -1 },
                onDragEnd = { dragged = -1 }
            ) { change, delta ->
                if (dragged >= 0) {
                    change.consume()
                    val current = draft.value.points[dragged]
                    val moved = Corner(current.x + delta.x / fit.width, current.y + delta.y / fit.height)
                    draft.value = draft.value.move(dragged, moved)
                }
            }
        }) {
            drawImage(image, dstOffset = fit.origin.round(), dstSize = fit.extent)
            val points = draft.value.points.map { fit.position(it) }
            val boundary = Path().apply {
                moveTo(points[0].x, points[0].y)
                for (i in 1..3) lineTo(points[i].x, points[i].y)
                close()
            }
            drawPath(Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(fit.origin.x, fit.origin.y, fit.origin.x + fit.width, fit.origin.y + fit.height))
                addPath(boundary)
            }, Color.Black.copy(alpha = .58f))
            if (dragged >= 0) {
                val thin = .75.dp.toPx()
                for (i in 1..2) {
                    val t = i / 3f
                    val white = Color.White.copy(alpha = .62f)
                    drawLine(white, lerp(points[0], points[1], t), lerp(points[3], points[2], t), thin)
                    drawLine(white, lerp(points[0], points[3], t), lerp(points[1], points[2], t), thin)
                }
            }
            drawPath(boundary, Color.Black.copy(alpha = .48f), style = Stroke(3.5.dp.toPx()))
            drawPath(boundary, color, style = Stroke(2.dp.toPx()))
            points.forEachIndexed { index, point ->
                if (index == focused || index == dragged) drawCircle(color.copy(alpha = .28f), 21.dp.toPx(), point)
                drawCircle(Color.Black.copy(alpha = .34f), 10.dp.toPx(), point)
                drawCircle(color, 9.dp.toPx(), point)
                drawCircle(Color.White, 5.dp.toPx(), point)
            }
            if (dragged >= 0) {
                val point = points[dragged]
                val radius = min(48.dp.toPx(), size.minDimension / 4.4f)
                val gap = radius + 6.dp.toPx()
                val lens = Offset(if (point.x < center.x) size.width - gap else gap, gap)
                val magnification = 2.6f
                val origin = lens - (point - fit.origin) * magnification
                val mask = Path().apply { addOval(Rect(lens, radius)) }
                clipPath(mask) {
                    drawCircle(Color(0xFF171719), radius, lens)
                    drawImage(
                        image, dstOffset = origin.round(), dstSize = IntSize(
                            (fit.width * magnification).roundToInt(), (fit.height * magnification).roundToInt()
                        )
                    )
                    val half = 10.dp.toPx()
                    for (vector in listOf(Offset(half, 0f), Offset(0f, half))) {
                        drawLine(Color.Black, lens - vector, lens + vector, strokeWidth = 3.dp.toPx())
                        drawLine(color, lens - vector, lens + vector, strokeWidth = 1.6.dp.toPx())
                    }
                }
                drawCircle(color, radius, lens, style = Stroke(2.dp.toPx()))
            }
        }
        listOf("Top left", "Top right", "Bottom right", "Bottom left").forEachIndexed { index, label ->
            fun adjust(dx: Float, dy: Float): Boolean {
                val current = draft.value.points[index]
                val moved = draft.value.move(index, Corner(current.x + dx, current.y + dy))
                if (moved == draft.value) return false
                draft.value = moved
                return true
            }
            Box(
                Modifier.offset {
                    val at = fit.position(draft.value.points[index]).round()
                    val half = 24.dp.roundToPx()
                    IntOffset(at.x - half, at.y - half)
                }.size(48.dp).semantics {
                    val corner = draft.value.points[index]
                    contentDescription = "$label corner"
                    stateDescription = "${(corner.x * 100).roundToInt()}% across, ${(corner.y * 100).roundToInt()}% down"
                    customActions = listOf(
                        CustomAccessibilityAction("Left") { adjust(-.01f, 0f) },
                        CustomAccessibilityAction("Right") { adjust(.01f, 0f) },
                        CustomAccessibilityAction("Up") { adjust(0f, -.01f) },
                        CustomAccessibilityAction("Down") { adjust(0f, .01f) }
                    )
                }.onFocusChanged {
                    if (it.isFocused) focused = index else if (focused == index) focused = -1
                }.onKeyEvent {
                    if (it.type != KeyEventType.KeyDown) false else when (it.key) {
                        Key.DirectionLeft -> adjust(-.01f, 0f)
                        Key.DirectionRight -> adjust(.01f, 0f)
                        Key.DirectionUp -> adjust(0f, -.01f)
                        Key.DirectionDown -> adjust(0f, .01f)
                        else -> false
                    }
                }.focusable()
            )
        }
    }
}

@Composable
internal fun FinishEditor(model: ScannerModel, page: ScanPage, wide: Boolean, done: () -> Unit) {
    var finish by rememberSaveable(page.key) { mutableStateOf(page.finish) }
    var all by rememberSaveable { mutableStateOf(false) }
    var compare by rememberSaveable(page.key) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        val shown = if (compare) Finish.Original else finish
        PageImage(
            model.storage, page.copy(finish = shown), 1280,
            modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                .semantics { contentDescription = "${shown.title} preview" }
        )
    }
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.padding(horizontal = 20.dp).padding(top = 14.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Finish.entries.forEach { value ->
                    val chosen = value == finish
                    val accent = if (chosen) colors.primary else colors.onSurfaceVariant
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier.weight(1f).clip(shape).selectable(chosen, role = Role.RadioButton) {
                            compare = false
                            finish = value
                        },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(Modifier.fillMaxWidth().height(80.dp)
                            .background(if (chosen) colors.primary.copy(alpha = .08f) else colors.surfaceContainer, shape)
                            .border(if (chosen) 2.dp else 1.dp, if (chosen) accent else colors.outlineVariant, shape)) {
                            PageImage(model.storage, page.copy(finish = value), 180, Modifier.fillMaxSize().padding(8.dp))
                            if (chosen) Icon(
                                Icons.Outlined.Check, null, tint = colors.onPrimary,
                                modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                                    .size(19.dp).background(colors.primary, CircleShape).padding(3.dp)
                            )
                        }
                        Text(
                            value.title, color = accent, style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
            if (model.book.pages.size > 1) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 62.dp).clip(RoundedCornerShape(16.dp))
                        .toggleable(all, role = Role.Switch) { all = it },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Apply to all ${model.book.pages.size} pages", style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    Switch(checked = all, onCheckedChange = null)
                }
            } else Spacer(Modifier.height(20.dp))
            ScanButton("Apply", Icons.Outlined.Check, {
                model.setFinish(finish, all)
                done()
            }, Modifier.fillMaxWidth(), primary = true)
        }
    }
    Column(Modifier.fillMaxSize()) {
        ScanHeader(if (compare) "Original page" else "Enhance", done) {
            IconToggleButton(
                checked = compare, onCheckedChange = { compare = it }, enabled = finish != Finish.Original
            ) {
                Icon(Icons.Outlined.Compare, if (compare) "Show edits" else "Show original")
            }
        }
        AdjustmentLayout(wide, preview, actions, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable
private fun AdjustmentLayout(
    wide: Boolean,
    image: @Composable (Modifier) -> Unit,
    actions: @Composable (Modifier) -> Unit,
    modifier: Modifier
) {
    if (wide) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Row(Modifier.widthIn(max = 1200.dp).fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                image(Modifier.weight(1.15f).fillMaxHeight())
                actions(Modifier.weight(1f).verticalScroll(rememberScrollState()))
            }
        }
    } else {
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            image(Modifier.weight(1f).fillMaxWidth())
            actions(Modifier.widthIn(max = 540.dp).fillMaxWidth().verticalScroll(rememberScrollState()))
        }
    }
}
