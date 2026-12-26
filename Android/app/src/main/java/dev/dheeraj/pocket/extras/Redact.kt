package dev.dheeraj.pocket.extras

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.dheeraj.pocket.scan.awaitScanResult
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

private data class ScreenImage(val input: ImportedFile, val preview: Bitmap)

private class CoverEditor(val source: ScreenImage) : Closeable {
    var marks by mutableStateOf(emptyList<Cover>())
    var active by mutableIntStateOf(-1)
    var white by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    val before = mutableStateListOf<List<Cover>>()
    val after = mutableStateListOf<List<Cover>>()

    fun remember(old: List<Cover>) {
        if (old == marks) return
        if (before.size >= 50) before.removeAt(0)
        before.add(old)
        after.clear()
        message = null
    }

    fun step(undo: Boolean) {
        val from = if (undo) before else after
        val to = if (undo) after else before
        if (from.isEmpty()) return
        to.add(marks)
        marks = from.removeAt(from.lastIndex)
        active = marks.lastIndex
        message = null
    }

    fun remove() {
        val old = marks
        if (active !in old.indices) return
        marks = old.filterIndexed { idx, _ -> idx != active }
        active = marks.lastIndex
        remember(old)
    }

    fun colour(next: Boolean) {
        white = next
        val old = marks
        if (active in old.indices && old[active].white != next) {
            marks = old.mapIndexed { n, mark -> if (n == active) mark.copy(white = next) else mark }
            remember(old)
        }
    }

    fun grab(stage: Stage, at: Offset, feedback: () -> Unit): MarkGesture? {
        val old = marks
        val selected = active
        val x = at.x
        val y = at.y
        val current = old.getOrNull(selected)?.bounds
        val handle = current?.corner(x, y, minOf(26f / stage.w, current.width * .4f),
            minOf(26f / stage.h, current.height * .4f)) ?: -1
        val hit = if (handle >= 0) selected else old.indexOfLast { it.bounds.contains(x, y) }
        if (hit < 0 && old.size >= 160) {
            message = "This copy already has 160 covers."
            return null
        }
        active = hit
        if (hit >= 0) white = old[hit].white
        var moved = false
        return object : MarkGesture {
            override fun drag(at: Offset) {
                if (kotlin.math.abs(at.x - x) * stage.w + kotlin.math.abs(at.y - y) * stage.h < 4f && !moved) return
                moved = true
                val bounds = when {
                    handle >= 0 -> old[hit].bounds.resize(handle, at.x, at.y)
                    hit >= 0 -> old[hit].bounds.move(at.x - x, at.y - y)
                    else -> Region.enclosing(x, y, at.x, at.y)
                }
                if (bounds.width * stage.w < 3 || bounds.height * stage.h < 3) return
                if (hit >= 0) marks = old.mapIndexed { i, item -> if (hit == i) item.copy(bounds = bounds) else item }
                else { marks = old + Cover(bounds, white); active = old.size }
            }
            override fun finish(cancelled: Boolean) {
                if (cancelled) {
                    marks = old
                    active = selected
                } else {
                    if (marks != old || hit >= 0) feedback()
                    remember(old)
                }
            }
        }
    }

    suspend fun suggest() {
        val image = source.preview
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        val result = try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                withTimeoutOrNull(9_000L) { recognizer.process(InputImage.fromBitmap(image, 0)).awaitScanResult() }
            } finally { recognizer.close() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (result == null) {
            message = "Text detection isn’t available yet. Drag over details to cover them."
            return
        }
        val old = marks
        val found = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            if (!HideHints.sensitive(line.text)) return@mapNotNull null
            val box = line.boundingBox ?: return@mapNotNull null
            val bounds = Region.enclosing(box.left / w, box.top / h, box.right / w, box.bottom / h)
                .pad(maxOf(5f, box.height() * .2f) / w, maxOf(3f, box.height() * .12f) / h)
            Cover(bounds, white)
        }.distinct().filter { next -> old.none { it.bounds == next.bounds } }.take(160 - old.size)
        marks = old + found
        active = -1
        remember(old)
        message = if (found.isEmpty()) "No new matches. Check names, faces and QR codes by hand."
            else count(found.size, "line") + " covered. Check for missed details."
    }

    override fun close() { source.input.file.delete() }
}

private class CoverState : Closeable {
    var editor by mutableStateOf<CoverEditor?>(null)
    override fun close() { editor?.close() }
}

@Composable
internal fun RedactScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val s = session.state { CoverState() }
    val picker = rememberPhotoPicker(session, false) { uris ->
        session.load("Opening image") {
            val copy = session.import(uris.first(), this)
            val image = PhotoEngine.preview(copy.file, 2150) ?: throw ToolException("Choose a readable photo or screenshot.")
            check()
            s.editor?.close()
            s.editor = CoverEditor(ScreenImage(copy, image))
        }
    }
    val editor = s.editor
    ToolStages(entry, session, delivery, onBack,
        if (editor == null) ({
            Column(Modifier.fillMaxSize()) {
                EmptyTool(Subject.Covers, "Hide names, numbers or faces with a solid cover. Save a clean PNG copy.", session) {
                    PhotoPickerActions(picker, "Choose image")
                }
            }
        }) else null) {
        editor ?: return@ToolStages
        val c = MaterialTheme.colorScheme
        val feedback = LocalHapticFeedback.current
        fun tick() = feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
        ToolFrame(entry.title, onBack, action = {
            IconButton({ editor.step(true); tick() }, enabled = editor.before.isNotEmpty()) {
                Icon(Icons.AutoMirrored.Outlined.Undo, "Undo")
            }
            IconButton({ editor.step(false); tick() }, enabled = editor.after.isNotEmpty()) {
                Icon(Icons.AutoMirrored.Outlined.Redo, "Redo")
            }
        }, rail = {
            session.problem?.let { Problem(it) }
            Actions(secondary = {
                QuietButton("Find details", { session.load("Looking for contact and account details") { editor.suggest() } })
            }, primary = {
                PrimaryButton("Review copy", {
                    val marks = editor.marks
                    session.produce("Making a flat copy") { folder ->
                        val saved = ScreenshotCopies.redact(editor.source.input.file, marks, File(folder, "Covered.png"), ::check)
                        Output(listOf(saved), note = "Check this copy before sharing. Only the visible pixels and solid covers are saved.")
                    }
                }, enabled = editor.marks.isNotEmpty())
            })
        }) {
            MarkupSurface(editor.source.preview, "Drag over a detail. Pinch to zoom.",
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                start = { stage, at -> editor.grab(stage, at, ::tick) }) { stage ->
                for (mark in editor.marks) drawRect(if (mark.white) Color.White else Color.Black,
                    stage.top(mark.bounds), stage.size(mark.bounds))
                editor.marks.getOrNull(editor.active)?.let { outline(stage, it.bounds, c.primary) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                listOf(false, true).forEach { white ->
                    val shade = if (white) Color.White else Color.Black
                    Box(Modifier.size(48.dp).clip(CircleShape).clickable { editor.colour(white); tick() }
                        .semantics { selected = white == editor.white; contentDescription = if (white) "White cover" else "Black cover" }
                        .padding(6.dp).border(if (editor.white == white) 2.dp else 1.dp,
                            if (editor.white == white) c.primary else c.outline, CircleShape)
                        .padding(5.dp).background(shade, CircleShape))
                }
                Text(count(editor.marks.size, "cover"), Modifier.weight(1f), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge)
                IconButton({
                    val old = editor.marks
                    editor.marks = old + Cover(Region.centered(.5f, .5f, .38f, .09f), editor.white)
                    editor.active = old.size
                    editor.remember(old)
                    tick()
                }, enabled = editor.marks.size < 160) { Icon(Icons.Outlined.Add, "Add a cover") }
                IconButton({ editor.remove(); tick() }, enabled = editor.active in editor.marks.indices) {
                    Icon(Icons.Outlined.DeleteOutline, "Remove selected cover")
                }
            }
            Text(editor.message ?: if (editor.marks.isEmpty()) "Drag across details to hide them. Pinch to zoom."
                else "Drag a cover to move it, or pull a corner to resize.",
                Modifier.fillMaxWidth().padding(horizontal = Gutter), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
}
