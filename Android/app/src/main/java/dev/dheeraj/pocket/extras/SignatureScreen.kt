package dev.dheeraj.pocket.extras

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.Closeable
import java.io.File
import kotlin.math.abs

private class InkSession : Closeable {
    var source by mutableStateOf<PdfSource?>(null)
    var page by mutableIntStateOf(0)
    var mark by mutableStateOf<InkMark?>(null)
    var drawing by mutableStateOf(false)
    var pen by mutableStateOf(InkColour.Blue)
    val pad = mutableStateListOf<List<InkPoint>>()
    fun change(pdf: PdfSource) {
        source?.close()
        source = pdf
        page = 0
        mark = null
        pad.clear()
    }
    override fun close() { source?.close() }
}

private val InkColour.tint get() = Color(0xff000000.toInt() or rgb)

@Composable
private fun InkPalette(value: InkColour, choose: (InkColour) -> Unit) {
    val c = MaterialTheme.colorScheme
    for (colour in InkColour.entries) {
        Box(Modifier.size(48.dp).clip(CircleShape).clickable { choose(colour) }
            .semantics { selected = colour == value; contentDescription = colour.label + " ink" }
            .padding(6.dp).border(if (colour == value) 2.dp else 1.dp,
                if (colour == value) c.primary else c.outline, CircleShape)
            .padding(4.dp).background(colour.tint, CircleShape))
    }
}

private fun DrawScope.drawInk(ink: Handwriting, tint: Color, weight: Float, locate: (InkPoint) -> Offset) {
    val p = Path()
    ink.strokes.forEach { stroke ->
        for ((i, sample) in stroke.withIndex()) {
            val point = locate(sample)
            if (i == 0) p.moveTo(point.x, point.y) else p.lineTo(point.x, point.y)
        }
    }
    drawPath(p, tint, style = Stroke(width = weight, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun DrawSignature(state: InkSession, place: (Handwriting, InkColour) -> Unit) {
    val touch = LocalHapticFeedback.current
    val saved = remember { state.pad.toList() }
    var ink by remember { mutableStateOf(state.pen) }
    fun dismiss() {
        state.pad.clear()
        state.pad.addAll(saved)
        state.drawing = false
    }
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 620.dp).fillMaxWidth().padding(12.dp),
            shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Your signature", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton({ state.pad.removeAt(state.pad.lastIndex) }, enabled = state.pad.isNotEmpty()) {
                        Icon(Icons.AutoMirrored.Outlined.Undo, "Undo stroke")
                    }
                    IconButton({ state.pad.clear() }, enabled = state.pad.isNotEmpty()) {
                        Icon(Icons.Outlined.DeleteOutline, "Clear pad")
                    }
                }
                val active = remember { mutableStateListOf<InkPoint>() }
                Box(Modifier.fillMaxWidth().padding(vertical = 10.dp).aspectRatio(1.84f)
                    .clip(RoundedCornerShape(17.dp)).background(Color(0xFFFFFDF9))) {
                    val quiet = Color(0xff767a80)
                    if (state.pad.isEmpty() && active.isEmpty()) {
                        Text("Sign with your finger", Modifier.align(Alignment.Center),
                            color = quiet, style = MaterialTheme.typography.bodyMedium)
                    }
                    Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Signature pad" }
                        .pointerInput(state) {
                            awaitEachGesture {
                                val down = awaitFirstDown(false)
                                down.consume()
                                // Units are proportional to the pad width along both axes. Rotation keeps the stroke aspect.
                                val units = 1000f / size.width.coerceAtLeast(1)
                                fun point(p: Offset) = InkPoint(p.x.coerceIn(0f,size.width.toFloat()) * units,
                                    p.y.coerceIn(0f,size.height.toFloat()) * units)
                                active.clear()
                                active.add(point(down.position))
                                val ok = drag(down.id) { change ->
                                    change.consume()
                                    val p = point(change.position)
                                    val last = active.last()
                                    if (active.size < 2500 && abs(last.x-p.x) + abs(last.y-p.y) > .65f) active.add(p)
                                }
                                if (ok && state.pad.size < 96) state.pad.add(active.toList())
                                active.clear()
                            }
                        }) {
                        val scale = size.width / 1000f
                        drawLine(Color(0xFFD5D7D9), Offset(size.width * .055f, size.height * .76f),
                            Offset(size.width * .945f, size.height * .76f), strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx())))
                        fun trace(samples: List<InkPoint>) {
                            if (samples.isEmpty()) return
                            val path = Path()
                            val first = samples.first()
                            path.moveTo(first.x * scale, first.y * scale)
                            for (i in 1 until samples.lastIndex) {
                                val p = samples[i]
                                val end = p.mid(samples[i+1])
                                path.quadraticTo(p.x * scale, p.y * scale, end.x * scale, end.y * scale)
                            }
                            path.lineTo(samples.last().x * scale, samples.last().y * scale)
                            drawPath(path, ink.tint, style = Stroke(7.5f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                        state.pad.forEach(::trace)
                        trace(active)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    InkPalette(ink) { ink = it; touch.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                    Spacer(Modifier.weight(1f))
                    Text("Drawing only", color = quiet, style = ExtraType.support)
                }
                val handwriting by remember { derivedStateOf { Handwriting.normalize(state.pad) } }
                Spacer(Modifier.height(12.dp))
                Actions(secondary = { TextButton({ dismiss() }) { Text("Cancel") } }) {
                    PrimaryButton("Place signature", {
                        handwriting?.let { place(it, ink) }
                        touch.performHapticFeedback(HapticFeedbackType.Confirm)
                    }, enabled = handwriting != null)
                }
            }
        }
    }
}

@Composable
internal fun SignatureScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { InkSession() }
    val pick = rememberPdfPicker(session, false) { uris ->
        session.load("Opening PDF") { session.importPdf(uris.first(),this)?.let(state::change) }
    }
    val source = state.source
    val empty: (@Composable () -> Unit)? = if (source == null) ({
        Column(Modifier.fillMaxSize()) {
            EmptyTool(Subject.Pen, "Draw a signature and place it on a page. Save a new PDF with the text intact.", session) {
                Actions { PrimaryButton("Choose PDF", pick, Modifier.fillMaxWidth()) }
            }
        }
    }) else null
    ToolStages(entry, session, delivery, onBack, empty) {
        source ?: return@ToolStages
        val touch = LocalHapticFeedback.current
        val c = MaterialTheme.colorScheme
        val page = state.page
        var rendered by remember(page, source) { mutableStateOf(false) }
        val preview by key(source, page) {
            produceState<android.graphics.Bitmap?>(source.previews.cached(page,1200)) {
                value = source.previews.page(page,1200)
                rendered = true
            }
        }
        val image = preview
        val aspect = if (image == null) .75f else image.width.toFloat() / image.height
        val mark = state.mark?.let { it.scale(aspect, it.box.width) }
        if (state.drawing) DrawSignature(state) { pen, colour ->
            state.pen = colour
            val box = mark?.box ?: Region.centered(.58f,.76f,.36f,.12f)
            state.mark = InkMark(pen, box, colour, mark?.stroke ?: .0125f).scale(aspect,box.width)
            state.drawing = false
        }
        ToolFrame(entry.title, onBack, action = {
            if (mark != null) IconButton({ state.mark = null; state.pad.clear() }) {
                Icon(Icons.Outlined.DeleteOutline, "Remove signature")
            }
            TextButton(pick) { Text("Change") }
        }, rail = {
            session.problem?.let { Problem(it) }
            if (mark == null) {
                Text(if (source.wasLocked) "The new PDF will be unlocked. This adds a drawing only."
                    else "Adds a drawing. Editing can invalidate existing digital signatures.",
                    style = ExtraType.small, color = quiet)
                PrimaryButton("Draw signature", { state.drawing = true }, Modifier.fillMaxWidth(), enabled = image != null)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Size", style = ExtraType.support)
                    Spacer(Modifier.width(10.dp))
                    Slider(mark.box.width, { new ->
                        if ((new * 12).toInt() != (mark.box.width * 12).toInt())
                            touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        state.mark = mark.scale(aspect, new)
                    }, Modifier.weight(1f).semantics { contentDescription = "Signature size" },
                        valueRange = .05f..maxOf(.051f,minOf(.96f,.96f*mark.pen.aspect/aspect)))
                    IconButton({ state.mark = mark.copy(stroke = if (mark.stroke > .015f) .007f else if (mark.stroke < .01f) .0125f else .021f) }) {
                        Icon(Icons.Outlined.LineWeight,"Change stroke thickness")
                    }
                }
                Actions(secondary = { QuietButton("Redraw", { state.drawing = true }) }) {
                    PrimaryButton("Review PDF", {
                        session.produce("Placing signature") { folder ->
                            val target = File(folder, FileNames.stem(source.name) + " signed.pdf")
                            PdfFile(source.file).use { PdfOps.sign(it, page, mark, target, this) }
                            Output(listOf(OutputFile(target, target.name, "application/pdf", count(source.pageCount, "page"), page)),
                                note = "Handwritten mark on page " + (page + 1) + ". " +
                                    if (source.wasLocked) "The copy has no password." else "This is a visible drawing only.")
                        }
                    }, enabled = image != null)
                }
            }
        }) {
            if (source.pageCount > 1) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ state.page--; touch.performHapticFeedback(HapticFeedbackType.SegmentTick) }, enabled = page > 0) {
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft,"Previous page")
                    }
                    Text("Page " + (page+1) + " of " + source.pageCount, style = ExtraType.support,
                        modifier = Modifier.padding(horizontal = 12.dp))
                    IconButton({ state.page++; touch.performHapticFeedback(HapticFeedbackType.SegmentTick) },
                        enabled = page + 1 < source.pageCount) {
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight,"Next page")
                    }
                }
            }
            val area = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 14.dp)
            if (image == null) Box(area, contentAlignment = Alignment.Center) {
                if (rendered) Text("This page can’t be previewed.", color = quiet) else CircularProgressIndicator()
            } else MarkupSurface(image, "Page preview. Drag the signature or tap to place it.", area, start = { stage, at ->
                mark?.let { old ->
                    val hit = old.box.contains(at.x, at.y)
                    val resize = old.box.corner(at.x, at.y, 30f / stage.w, 30f / stage.h) == 3
                    fun move(p: Offset) {
                        val box = old.box
                        state.mark = when {
                            resize -> old.scale(aspect, box.width + 2f * (p.x - at.x))
                            hit -> old.copy(box = box.move(p.x - at.x,p.y - at.y))
                            else -> old.copy(box = Region.centered(p.x,p.y,box.width,box.height))
                        }
                    }
                    if (!hit && !resize) move(at)
                    object : MarkGesture {
                        override fun drag(at: Offset) = move(at)
                        override fun finish(cancelled: Boolean) {
                            if (cancelled) state.mark = old
                            else touch.performHapticFeedback(HapticFeedbackType.GestureEnd)
                        }
                    }
                }
            }) { stage ->
                if (mark != null) {
                    val box = mark.box
                    drawInk(mark.pen, mark.colour.tint, box.width * stage.w * mark.stroke) { point ->
                        stage.point(box.l + box.width * point.x, box.t + box.height * point.y)
                    }
                    outline(stage,box,c.primary,false)
                }
            }
            if (mark != null) Text("Tap to place, drag to move, or pinch to zoom.", Modifier.fillMaxWidth().padding(top = 10.dp),
                style = ExtraType.small, textAlign = TextAlign.Center, color = quiet)
        }
    }
}
