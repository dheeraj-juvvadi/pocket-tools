package dev.dheeraj.pocket.extras

import android.app.Application
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.Closeable
import java.io.File
import java.io.IOException

// Merge

private class MergeState : Closeable {
    val files = mutableStateListOf<PdfSource>()
    override fun close() = files.forEach(PdfSource::close)
}

@Composable
internal fun MergeScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { MergeState() }
    val pick = rememberPdfPicker(session, many = true) { uris ->
        session.load("Opening") {
            uris.forEachIndexed { index, uri ->
                step(index, uris.size)
                session.importPdf(uri, this)?.let(state.files::add)
            }
        }
    }
    val pages = state.files.sumOf { it.pageCount }
    val empty: (@Composable () -> Unit)? = if (state.files.isNotEmpty()) null else ({ Column(Modifier.fillMaxSize()) { EmptyTool(
        Subject.Pages, "Joins files in any order. Text stays selectable.", session,
    ) { Actions { PrimaryButton("Choose PDFs", pick) } } } })

    ToolStages(entry, session, delivery, onBack, empty, units = pages) {
        val reorder = rememberReorder(canMove = { it is File }) { from, to ->
            state.files.move(state.files.indexOfFirst { it.file == from }, state.files.indexOfFirst { it.file == to })
        }
        ToolFrame(
            entry.title, onBack,
            rail = {
                session.problem?.let { Problem(it) }
                Actions(
                    secondary = { QuietButton("Add", pick, icon = Icons.Outlined.Add) },
                    primary = {
                        PrimaryButton("Merge ${state.files.size} PDFs", enabled = state.files.size > 1, onClick = {
                            val files = state.files.toList()
                            session.produce("Merging") { folder ->
                                val target = File(folder, "merged.pdf")
                                val open = ArrayList<PdfFile>()
                                try {
                                    files.forEach { open += PdfFile(it.file) }
                                    PdfOps.merge(open.zip(files) { pdf, source -> pdf to FileNames.stem(source.name) }, target, this)
                                } finally {
                                    open.forEach(PdfFile::close)
                                }
                                val name = FileNames.stem(files[0].name) + " merged.pdf"
                                Output(listOf(OutputFile(target, name, PDF, count(pages, "page"))))
                            }
                        })
                    },
                )
            },
        ) {
            LazyVerticalGrid(
                GridCells.Fixed(1), Modifier.fillMaxSize(), reorder.grid,
                contentPadding = PaddingValues(horizontal = Gutter),
            ) {
                item(key = "figure") {
                    Figure(
                        "$pages", if (pages == 1) "page" else "pages",
                        "${count(state.files.size, "file")} · ${Sizes.format(state.files.sumOf { it.size })}",
                        Modifier.padding(top = 12.dp, bottom = 20.dp),
                    )
                }
                itemsIndexed(state.files, key = { _, it -> it.file }) { index, source ->
                    MergeRow(source, index, state, reorder, Modifier.animateItem(placementSpec = null))
                }
            }
        }
    }
}

@Composable
private fun MergeRow(source: PdfSource, index: Int, state: MergeState, reorder: ReorderState, modifier: Modifier) {
    val held = reorder.dragged == source.file
    Column(
        modifier.reorderable(reorder, source.file).clip(RoundedCornerShape(if (held) 20.dp else 0.dp))
            .background(if (held) control else Color.Transparent)
            .moveActions(index, state.files.size) { state.files.move(index, it) },
    ) {
        Hairline()
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            OrderMark(index + 1, on = false)
            Spacer(Modifier.width(12.dp))
            if (!largeText) PageThumb(source.previews, 0, 0, Modifier.width(44.dp).height(58.dp))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(source.name, style = ExtraType.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${count(source.pageCount, "page")} · ${Sizes.format(source.size)}", style = ExtraType.support, color = quiet)
            }
            IconButton({ state.files.remove(source); source.close() }) {
                Icon(Icons.Outlined.Close, "Remove ${source.name}", tint = quiet)
            }
            Box(Modifier.size(48.dp).dragHandle(reorder, source.file, immediate = true), Alignment.Center) {
                Icon(Icons.Outlined.DragHandle, "Drag to reorder", tint = quiet)
            }
        }
    }
}

// Choosing pages, shared by Split and PDF to images

internal enum class SplitMode(val label: String) { One("One PDF"), Each("Every page"), Groups("Groups") }

private class PagesState(private val startSelected: Boolean) : Closeable {
    var source: PdfSource? by mutableStateOf(null)
        private set
    var range by mutableStateOf("")
        private set
    var mode by mutableStateOf(SplitMode.One)
    var group by mutableStateOf("5")
    var format by mutableStateOf(PhotoFormat.Jpeg)
    var dpi by mutableIntStateOf(150)

    /** Null while the typed range can't be read. */
    val pages: List<Int>? by derivedStateOf { source?.let { PageRanges.parse(range, it.pageCount) } }

    fun open(next: PdfSource) {
        source?.close()
        source = next
        range = if (startSelected) PageRanges.format(0 until next.pageCount) else ""
    }

    fun type(text: String) { range = text }

    fun toggle(page: Int) {
        val current = pages ?: return
        // Keeps a typed order such as "5, 1" and only sorts when the pages are already in order.
        val next = if (page in current) current - page else current + page
        range = if (current == current.sorted()) PageRanges.format(next) else next.joinToString(", ") { "${it + 1}" }
    }

    override fun close() { source?.close() }
}

private const val PDF = "application/pdf"

@Composable
private fun singlePdfPicker(session: ExtraSession, open: (PdfSource) -> Unit) =
    rememberPdfPicker(session, many = false) { uris ->
        session.load("Opening") { session.importPdf(uris[0], this)?.let(open) }
    }

@Composable
private fun pdfStart(ready: Boolean, fact: String, session: ExtraSession, pick: () -> Unit): (@Composable () -> Unit)? =
    if (ready) null else ({ Column(Modifier.fillMaxSize()) { EmptyTool(Subject.Pages, fact, session) { Actions { PrimaryButton("Choose PDF", pick) } } } })

@Composable
private fun ChangeButton(pick: () -> Unit) = TextButton(pick) { Text("Change", style = ExtraType.support, color = quiet) }

@Composable
internal fun SplitScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { PagesState(startSelected = false) }
    val pick = singlePdfPicker(session, state::open)
    val source = state.source
    ToolStages(
        entry, session, delivery, onBack,
        pdfStart(source != null, "Takes out the pages you pick. The original stays as it is.", session, pick),
        units = state.pages?.size,
    ) {
        source ?: return@ToolStages
        val pages = state.pages.orEmpty()
        val group = state.group.toIntOrNull()?.takeIf { it > 0 }
        val files = when (state.mode) {
            SplitMode.One -> 1
            SplitMode.Each -> pages.size
            SplitMode.Groups -> if (group == null) 0 else (pages.size + group - 1) / group
        }
        ToolFrame(
            entry.title, onBack, action = { ChangeButton(pick) },
            rail = {
                session.problem?.let { Problem(it) }
                Segmented(SplitMode.entries.map { it to it.label }, state.mode, { state.mode = it })
                Actions(
                    secondary = {
                        if (state.mode == SplitMode.Groups) {
                            NumberField(state.group, { state.group = it }, "Pages in each", "", Modifier.width(140.dp))
                        }
                    },
                    primary = {
                        val label = if (pages.isEmpty()) "Choose pages" else if (files == 1) "Extract ${count(pages.size, "page")}" else "Make $files PDFs"
                        PrimaryButton(label, { session.split(source, pages, state.mode, group ?: 1) }, enabled = pages.isNotEmpty() && files > 0)
                    },
                )
            },
        ) { PagePicker(source, state, "of ${count(source.pageCount, "page")}") }
    }
}

private fun ExtraSession.split(source: PdfSource, pages: List<Int>, mode: SplitMode, group: Int) = produce("Copying pages") { folder ->
    val parts = when (mode) {
        SplitMode.One -> listOf(pages)
        SplitMode.Each -> pages.chunked(1)
        SplitMode.Groups -> pages.chunked(group)
    }
    val stem = FileNames.stem(source.name)
    PdfFile(source.file).use { pdf ->
        Output(parts.mapIndexed { index, part ->
            val target = File(folder, "$index.pdf")
            PdfOps.select(pdf, part.map { PagePick(it) }, target, keepOutline = false, part(index, parts.size))
            val range = PageRanges.format(part)
            val label = (if (part.size == 1) "page " else "pages ") + range
            // Long, scattered selections would make an unreadable file name.
            OutputFile(target, if (range.length <= 24) "$stem $label.pdf" else "$stem extract.pdf", PDF, count(part.size, "page"))
        }).named()
    }
}

/** Gives every file in the batch its own name on disk as well, because sharing shows that one. */
private fun Output.named(): Output {
    val names = FileNames.unique(files.map { it.name })
    return Output(
        files.zip(names) { old, name ->
            val renamed = File(old.file.parentFile, name)
            OutputFile(if (old.file.renameTo(renamed)) renamed else old.file, name, old.mime, old.detail)
        },
        before, note,
    )
}

@Composable
private fun PagePicker(source: PdfSource, state: PagesState, unit: String) {
    val chosen = state.pages.orEmpty().toSet()
    LazyVerticalGrid(
        GridCells.Adaptive(96.dp), Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "head") {
            Column(Modifier.padding(top = 12.dp, bottom = 8.dp), Arrangement.spacedBy(16.dp)) {
                Figure("${chosen.size}", unit, source.name)
                Field(
                    state.range, state::type, "Pages",
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    error = if (state.pages == null) "Use numbers from 1 to ${source.pageCount}, such as 1-3, 7" else null,
                    trailing = {
                        val all = chosen.size == source.pageCount
                        TextButton({ state.type(if (all) "" else PageRanges.format(0 until source.pageCount)) }) {
                            Text(if (all) "None" else "All", style = ExtraType.support)
                        }
                    },
                )
            }
        }
        items(source.pageCount, key = { it }) { page ->
            val on = page in chosen
            PageTile(
                Modifier.toggleable(on, role = Role.Checkbox) { state.toggle(page) }.semantics { contentDescription = "Page ${page + 1}" },
                on,
            ) {
                PageThumb(source.previews, page, 0, Modifier.fillMaxSize())
                OrderMark(page + 1, on, Modifier.align(Alignment.BottomStart).padding(6.dp))
            }
        }
    }
}

private val PageShape = RoundedCornerShape(10.dp)

@Composable
private fun PageTile(modifier: Modifier, on: Boolean, outer: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) = Box(
    outer.aspectRatio(PAGE_RATIO).clip(PageShape).then(modifier).background(control).border(selectionBorder(on), PageShape),
    content = content,
)

private const val PAGE_RATIO = 0.72f

/** One page, drawn when it scrolls into view and turned by [turn] degrees. */
@Composable
private fun PageThumb(previews: PagePreviews, page: Int, turn: Int, modifier: Modifier) {
    val picture by produceState<Bitmap?>(previews.cached(page, THUMB), previews, page) { value = previews.page(page, THUMB) }
    Box(modifier.clip(PageShape).background(control)) {
        Picture(
            picture, null,
            Modifier.fillMaxSize().graphicsLayer {
                rotationZ = turn.toFloat()
                val fit = if (turn % 180 != 0) size.width / size.height else 1f
                scaleX = fit
                scaleY = fit
            },
            ContentScale.Fit,
        )
    }
}

private const val THUMB = 240

// PDF to images

@Composable
internal fun PdfToImagesScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { PagesState(startSelected = true) }
    val pick = singlePdfPicker(session, state::open)
    val source = state.source
    val app = LocalContext.current.applicationContext as Application
    ToolStages(
        entry, session, delivery, onBack,
        pdfStart(source != null, "Saves each page as a picture.", session, pick), units = state.pages?.size,
    ) {
        source ?: return@ToolStages
        val pages = state.pages.orEmpty()
        ToolFrame(
            entry.title, onBack, action = { ChangeButton(pick) },
            rail = {
                session.problem?.let { Problem(it) }
                Segmented(listOf(100 to "Small", 150 to "Screen", 300 to "Print"), state.dpi, { state.dpi = it })
                Actions(
                    secondary = {
                        Segmented(
                            listOf(PhotoFormat.Jpeg to "JPG", PhotoFormat.Png to "PNG"), state.format, { state.format = it },
                            Modifier.width(140.dp),
                        )
                    },
                    primary = {
                        PrimaryButton(
                            if (pages.isEmpty()) "Choose pages" else "Make ${count(pages.size, "image")}",
                            { session.exportImages(app, source, pages, state.format, state.dpi) }, enabled = pages.isNotEmpty(),
                        )
                    },
                )
            },
        ) { PagePicker(source, state, "of ${count(source.pageCount, "page")}") }
    }
}

private fun ExtraSession.exportImages(app: Application, source: PdfSource, pages: List<Int>, format: PhotoFormat, dpi: Int) =
    produce("Drawing pages") { folder ->
        val stem = FileNames.stem(source.name)
        val digits = "${source.pageCount}".length
        val budget = PhotoEngine.pixelBudget(app).coerceAtMost(24_000_000)
        var reduced = 0
        val renderer: PdfRenderer = PagePreviews.open(source.file)
        renderer.use {
            val files = pages.mapIndexed { index, page ->
                step(index, pages.size)
                val name = "$stem ${"${page + 1}".padStart(digits, '0')}.${format.extension}"
                val target = File(folder, name)
                val made = PdfImages.export(renderer, page, dpi, format, budget, target)
                if (made.reduced) reduced++
                OutputFile(target, name, format.mime, "${made.width} × ${made.height}")
            }
            step(pages.size, pages.size)
            val note = if (reduced > 0) "${count(reduced, "page")} too large for full size. Saved at the most this phone can draw." else null
            Output(files, note = note)
        }
    }

// Organise

private data class Leaf(val page: Int, val turn: Int = 0)

private class OrganizeState : Closeable {
    var source: PdfSource? by mutableStateOf(null)
        private set
    val leaves = mutableStateListOf<Leaf>()
    val picked = mutableStateListOf<Int>()
    private val history = mutableStateListOf<List<Leaf>>()
    val canUndo get() = history.isNotEmpty()

    fun open(next: PdfSource) {
        source?.close()
        source = next
        history.clear()
        picked.clear()
        leaves.clear()
        leaves += List(next.pageCount) { Leaf(it) }
    }

    fun remember() {
        history += leaves.toList()
        if (history.size > 30) history.removeAt(0)
    }

    fun undo() {
        val last = history.removeLastOrNull() ?: return
        leaves.clear()
        leaves += last
        picked.retainAll(last.map { it.page }.toSet())
    }

    fun toggle(page: Int) { if (!picked.remove(page)) picked += page }

    fun rotate() {
        remember()
        for (i in leaves.indices) if (leaves[i].page in picked) leaves[i] = leaves[i].copy(turn = (leaves[i].turn + 90) % 360)
    }

    fun remove() {
        remember()
        leaves.removeAll { it.page in picked }
        picked.clear()
    }

    fun shift(by: Int) {
        val from = leaves.indexOfFirst { it.page == picked.singleOrNull() }
        if (from < 0 || from + by !in leaves.indices) return
        remember()
        leaves.move(from, from + by)
    }

    override fun close() { source?.close() }
}

@Composable
internal fun OrganizeScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { OrganizeState() }
    val pick = singlePdfPicker(session, state::open)
    val source = state.source
    ToolStages(
        entry, session, delivery, onBack,
        pdfStart(source != null, "Moves, turns and removes pages. The original stays as it is.", session, pick), units = state.leaves.size,
    ) {
        source ?: return@ToolStages
        val reorder = rememberReorder(canMove = { it is Int }, onLift = state::remember) { from, to ->
            state.leaves.move(state.leaves.indexOfFirst { it.page == from }, state.leaves.indexOfFirst { it.page == to })
        }
        ToolFrame(
            entry.title, onBack,
            action = {
                if (state.canUndo) IconButton(state::undo) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo") } else ChangeButton(pick)
            },
            rail = {
                session.problem?.let { Problem(it) }
                if (state.picked.isEmpty()) {
                    Actions {
                        PrimaryButton("Save ${count(state.leaves.size, "page")}", enabled = state.canUndo && state.leaves.isNotEmpty(), onClick = {
                            val leaves = state.leaves.toList()
                            session.produce("Arranging pages") { folder ->
                                val name = FileNames.stem(source.name) + " organised.pdf"
                                val target = File(folder, name)
                                PdfFile(source.file).use { pdf ->
                                    PdfOps.select(pdf, leaves.map { PagePick(it.page, it.turn) }, target, keepOutline = true, this)
                                }
                                Output(listOf(OutputFile(target, name, PDF, count(leaves.size, "page"))))
                            }
                        })
                    }
                } else {
                    val single = state.leaves.indexOfFirst { it.page == state.picked.singleOrNull() }
                    Actions(
                        secondary = {
                            PageAction(Icons.AutoMirrored.Outlined.RotateRight, "Rotate", state::rotate)
                            PageAction(Icons.Outlined.DeleteOutline, "Remove", state::remove, state.picked.size < state.leaves.size)
                            PageAction(Icons.AutoMirrored.Outlined.ArrowBack, "Move earlier", { state.shift(-1) }, single > 0)
                            PageAction(Icons.AutoMirrored.Outlined.ArrowForward, "Move later", { state.shift(1) }, single in 0 until state.leaves.lastIndex)
                        },
                        primary = { PrimaryButton("Done", state.picked::clear) },
                    )
                }
            },
        ) {
            LazyVerticalGrid(
                GridCells.Adaptive(96.dp), Modifier.fillMaxSize(), reorder.grid,
                contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "head") {
                    val removed = source.pageCount - state.leaves.size
                    val caption = when {
                        state.picked.isNotEmpty() -> "${state.picked.size} selected"
                        removed > 0 -> "${count(removed, "page")} removed · ${source.name}"
                        else -> source.name
                    }
                    Figure("${state.leaves.size}", if (state.leaves.size == 1) "page" else "pages", caption, Modifier.padding(top = 12.dp, bottom = 8.dp))
                }
                itemsIndexed(state.leaves, key = { _, leaf -> leaf.page }) { index, leaf ->
                    val on = leaf.page in state.picked
                    PageTile(
                        Modifier.dragHandle(reorder, leaf.page, immediate = false)
                            .toggleable(on, role = Role.Checkbox) { state.toggle(leaf.page) }
                            .moveActions(index, state.leaves.size) { state.remember(); state.leaves.move(index, it) }
                            .semantics { contentDescription = "Page ${index + 1}" },
                        on, outer = Modifier.reorderable(reorder, leaf.page),
                    ) {
                        PageThumb(source.previews, leaf.page, leaf.turn, Modifier.fillMaxSize())
                        OrderMark(index + 1, on, Modifier.align(Alignment.BottomStart).padding(6.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun PageAction(icon: ImageVector, name: String, onClick: () -> Unit, enabled: Boolean = true) =
    IconButton(onClick, Modifier.size(48.dp).clip(CircleShape).background(control), enabled) { Icon(icon, name) }

// Compress

internal class LimitState(initial: Long? = null) {
    var custom by mutableStateOf("")
        private set
    var preset: Long? by mutableStateOf(initial)
        private set
    val bytes: Long? get() = preset ?: custom.toLongOrNull()?.takeIf { it > 0 }?.times(1000)

    fun choose(value: Long?) { preset = value; custom = "" }
    fun type(text: String) { custom = text; preset = null }
}

/** Upload limits people meet on forms, plus their own number. */
@Composable
internal fun LimitPicker(state: LimitState, options: List<Long>) {
    if (options.isNotEmpty()) Presets(options.map { it to Sizes.format(it) }, state.preset, state::choose)
    NumberField(state.custom, state::type, if (options.isEmpty()) "Limit" else "Another limit", "KB")
}

private class CompressState(private val initialKB: Int?) : Closeable {
    var source: PdfSource? by mutableStateOf(null)
        private set
    var toLimit by mutableStateOf(initialKB != null)
    var level by mutableStateOf(PdfLevel.Balanced)
    val limit = LimitState()

    /** Only limits this file is still over. */
    val limits get() = listOf(100_000L, 200_000, 500_000, 1_000_000, 2_000_000, 5_000_000).filter { it < (source?.size ?: 0) }

    fun open(next: PdfSource) {
        source?.close()
        source = next
        if (initialKB != null) limit.type(initialKB.toString()) else limit.choose(limits.lastOrNull())
    }
    override fun close() { source?.close() }
}

@Composable
internal fun CompressPdfScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit,
                              initialKB: Int? = null) {
    val state = session.state { CompressState(initialKB) }
    val pick = singlePdfPicker(session, state::open)
    val source = state.source
    ToolStages(entry, session, delivery, onBack, pdfStart(source != null, "Shrinks the pictures inside. Text stays sharp.", session, pick)) {
        source ?: return@ToolStages
        ToolFrame(
            entry.title, onBack, action = { ChangeButton(pick) },
            rail = {
                session.problem?.let { Problem(it) }
                val limit = state.limit.bytes
                Actions { PrimaryButton("Compress", { session.compress(source, if (state.toLimit) limit else null, state.level) }, enabled = !state.toLimit || limit != null) }
            },
        ) {
            ScrollingContent {
                Spacer(Modifier.height(12.dp))
                val (value, unit) = Sizes.split(source.size)
                Figure(value, unit, "${source.name} · ${count(source.pageCount, "page")}")
                Spacer(Modifier.height(24.dp))
                Setting("Make it") {
                    Segmented(listOf(false to "Smaller", true to "Under a limit"), state.toLimit, { state.toLimit = it })
                    if (state.toLimit) LimitPicker(state.limit, state.limits)
                    else {
                        Segmented(listOf(PdfLevel.Light, PdfLevel.Balanced, PdfLevel.Small).map { it to it.label }, state.level, { state.level = it })
                        Text(
                            when (state.level) {
                                PdfLevel.Light -> "Pictures stay good enough to print."
                                PdfLevel.Balanced -> "Pictures stay clear on any screen."
                                else -> "Pictures get soft. Good for email and uploads."
                            },
                            style = ExtraType.support, color = quiet,
                        )
                    }
                }
            }
        }
    }
}

private fun ExtraSession.compress(source: PdfSource, limit: Long?, level: PdfLevel) = produce("Shrinking pictures") { folder ->
    if (limit != null && source.size < limit && !source.wasLocked) {
        throw ToolException("This PDF is already ${Sizes.format(source.size)}, which is under your limit.")
    }
    val name = FileNames.stem(source.name) + " compressed.pdf"
    val best = File(folder, name)
    val levels = if (limit == null) listOf(level) else PdfLevel.entries
    PdfFile(source.file).use { pdf ->
        for ((index, attempt) in levels.withIndex()) {
            val trial = File(folder, "trial.pdf")
            PdfShrinker(pdf, attempt).write(trial, part(index, levels.size))
            if (!best.exists() || trial.length() < best.length()) {
                best.delete()
                if (!trial.renameTo(best)) throw IOException("rename failed")
            } else {
                trial.delete()
            }
            if (limit != null && best.length() < limit) break
        }
    }
    if (best.length() >= source.size * 97 / 100) {
        throw ToolException("Pocket couldn't make this PDF smaller. It has little or no picture data to shrink.")
    }
    val note = if (limit != null && best.length() >= limit) "${Sizes.format(limit)} isn't reachable without making pages unreadable. This is the smallest version." else null
    Output(listOf(OutputFile(best, name, PDF, count(source.pageCount, "page"))), source.size, note)
}

// Password

private class PasswordState : Closeable {
    var source: PdfSource? by mutableStateOf(null)
        private set
    var password by mutableStateOf("")
    var again by mutableStateOf("")

    fun open(next: PdfSource) { source?.close(); source = next; password = ""; again = "" }
    override fun close() { source?.close() }
}

@Composable
internal fun PdfPasswordScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { PasswordState() }
    val pick = singlePdfPicker(session, state::open)
    val source = state.source
    ToolStages(entry, session, delivery, onBack, pdfStart(source != null, "Adds a password, or removes one you know.", session, pick)) {
        source ?: return@ToolStages
        val stem = FileNames.stem(source.name)
        val pages = count(source.pageCount, "page")
        val matches = state.password == state.again
        ToolFrame(
            entry.title, onBack, action = { ChangeButton(pick) },
            rail = {
                session.problem?.let { Problem(it) }
                Actions {
                    if (source.wasLocked) PrimaryButton("Remove password", {
                        session.produce("Unlocking") { folder ->
                            val name = "$stem unlocked.pdf"
                            Output(listOf(OutputFile(source.file.copyTo(File(folder, name)), name, PDF, pages)))
                        }
                    }) else PrimaryButton("Add password", enabled = state.password.isNotEmpty() && matches, onClick = {
                        val password = state.password
                        session.produce("Locking") { folder ->
                            val name = "$stem locked.pdf"
                            val target = File(folder, name)
                            PdfFile(source.file).use { PdfOps.rewrite(it, target, PdfEncryptor(password), this) }
                            Output(listOf(OutputFile(target, name, PDF, pages)))
                        }
                    })
                }
            },
        ) {
            ScrollingContent {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PageThumb(source.previews, 0, 0, Modifier.width(72.dp).aspectRatio(PAGE_RATIO))
                    Column(Modifier.padding(start = 16.dp)) {
                        Text(source.name, style = ExtraType.title, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text("$pages · ${Sizes.format(source.size)}", style = ExtraType.support, color = quiet)
                    }
                }
                Spacer(Modifier.height(24.dp))
                if (source.wasLocked) {
                    Setting("Password accepted") { Text("The new copy opens without it. The original stays locked.", style = ExtraType.support, color = quiet) }
                } else {
                    Setting("New password") {
                        PasswordField(state.password, { state.password = it }, "Password", ImeAction.Next)
                        PasswordField(
                            state.again, { state.again = it }, "Type it again", ImeAction.Done,
                            error = if (state.again.isNotEmpty() && !state.password.startsWith(state.again) && !matches) "The passwords don't match." else null,
                        )
                        Text("Nobody can recover a forgotten password, including Pocket.", style = ExtraType.support, color = quiet)
                    }
                }
            }
        }
    }
}
