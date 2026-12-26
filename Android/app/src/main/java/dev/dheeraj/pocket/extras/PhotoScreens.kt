package dev.dheeraj.pocket.extras

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.UploadSetup
import dev.dheeraj.pocket.fit.LimitChooser
import dev.dheeraj.pocket.fit.displayBytes
import dev.dheeraj.pocket.fit.exactBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal class PhotoSource(imported: ImportedFile, val dimensions: Size, val details: List<PhotoDetail>) : Closeable {
    val file = imported.file
    val name = imported.name
    val size = imported.size
    override fun close() { file.delete() }
}

internal suspend fun ExtraSession.importPhotos(
    uris: List<Uri>, ticker: Ticker, readDetails: Boolean, into: MutableList<PhotoSource>,
) {
    if (uris.size > 100 - into.size) throw ToolException("Choose up to 100 photos at a time.")
    val skipped = ArrayList<String>()
    uris.forEachIndexed { index, uri ->
        ticker.step(index, uris.size)
        val imported = import(uri, ticker)
        val size = PhotoEngine.size(imported.file)
        if (size == null) {
            skipped += imported.name
            imported.file.delete()
        } else {
            into += PhotoSource(imported, size, if (readDetails) PhotoEngine.details(imported.file) else emptyList())
        }
    }
    if (skipped.isNotEmpty()) {
        val names = skipped.take(2).joinToString(", ") + if (skipped.size > 2) " and ${skipped.size - 2} more" else ""
        throw ToolException("Pocket can't read $names. This phone may not support the format.")
    }
}

@Composable
private fun Thumbnail(photo: PhotoSource, modifier: Modifier) {
    val picture by produceState<Bitmap?>(null, photo) {
        value = withContext(Dispatchers.IO) { PhotoEngine.preview(photo.file, 320) }
    }
    Picture(picture, null, modifier)
}

@Composable
private fun RemoveMark(name: String, onClick: () -> Unit, modifier: Modifier) = Box(
    modifier.size(44.dp).clip(CircleShape).clickable(onClickLabel = "Remove $name", onClick = onClick)
        .semantics { contentDescription = "Remove $name" },
    Alignment.TopEnd,
) {
    Box(
        Modifier.padding(6.dp).size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.background.copy(alpha = 0.88f)),
        Alignment.Center,
    ) { Icon(Icons.Outlined.Close, null, Modifier.size(16.dp)) }
}

/** The picked photos, starting with the way to add more. */
@Composable
private fun Tray(photos: MutableList<PhotoSource>, add: () -> Unit, side: Dp = 88.dp) = LazyRow(
    contentPadding = PaddingValues(horizontal = Gutter), horizontalArrangement = Arrangement.spacedBy(10.dp),
) {
    item(key = "add") {
        Box(
            Modifier.size(side).clip(RoundedCornerShape(10.dp)).background(control).tap("Add photos", add),
            Alignment.Center,
        ) { Icon(Icons.Outlined.Add, "Add photos") }
    }
    items(photos, key = { it.file.path }) { photo ->
        Box(Modifier.animateItem()) {
            Thumbnail(photo, Modifier.size(side))
            RemoveMark(photo.name, { photos.remove(photo); photo.close() }, Modifier.align(Alignment.TopEnd))
        }
    }
}

@Composable
private fun photoStart(ready: Boolean, fact: String, session: ExtraSession, picker: PhotoPicker): (@Composable () -> Unit)? =
    if (ready) null else ({
        Column(Modifier.fillMaxSize()) {
            EmptyTool(Subject.Photos, fact, session) { PhotoPickerActions(picker, "Choose photos") }
        }
    })

// Shrink, resize and convert

private enum class Shape(val label: String) { Original("Original"), Edge("Longest side"), Exact("Exact") }

private class ShrinkState(setup: UploadSetup?) : Closeable {
    val fitting = setup?.kb != null
    val photos = mutableStateListOf<PhotoSource>()
    var toLimit by mutableStateOf(fitting)
    var together by mutableStateOf(setup?.together == true)
    var quality by mutableFloatStateOf(80f)
    var limit by mutableStateOf((setup ?: UploadSetup(kb = 200)).draft(batch = true).copy(exact = false))
    var shape by mutableStateOf(if (setup?.exact == true) Shape.Exact else Shape.Original)
    var edge by mutableIntStateOf(2048)
    var crop by mutableStateOf(setup?.crop == true)
    var width by mutableStateOf(setup?.width?.toString().orEmpty())
    var height by mutableStateOf(setup?.height?.toString().orEmpty())
    var format: PhotoFormat? by mutableStateOf(if (fitting) PhotoFormat.Jpeg else null)
    var strip by mutableStateOf(true)

    /** Null while a number is missing or out of range. */
    fun options(): PhotoOptions? {
        val rule = if (toLimit) {
            val kb = limit.kb ?: return null
            if (together && kb < photos.size) return null
            SizeRule.Under(kb * 1_000L)
        } else SizeRule.Quality(quality.roundToInt())
        val resize = when (shape) {
            Shape.Original -> Resize.Original
            Shape.Edge -> Resize.LongEdge(edge)
            Shape.Exact -> {
                val w = width.toIntOrNull() ?: return null
                val h = height.toIntOrNull() ?: return null
                if (w < 1 || h < 1 || w.toLong() * h > MAX_EXACT) return null
                Resize.Exact(w, h, crop)
            }
        }
        return PhotoOptions(rule, resize, format, keepDetails = !strip)
    }

    override fun close() = photos.forEach(PhotoSource::close)

    companion object { const val MAX_EXACT = 24_000_000L }
}

@Composable
internal fun ShrinkPhotosScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit, setup: UploadSetup? = null) {
    val state = session.state { ShrinkState(setup) }
    val app = LocalContext.current.applicationContext as Application
    val picker = rememberPhotoPicker(session, many = true) { uris ->
        session.load("Opening") { session.importPhotos(uris, this, readDetails = false, state.photos) }
    }
    ToolStages(
        entry, session, delivery, onBack,
        photoStart(state.photos.isNotEmpty(), "Makes photos fit a size, a shape or a format.", session, picker), units = state.photos.size,
    ) {
        val options = state.options()
        val photos = state.photos
        ToolFrame(
            entry.title, onBack,
            rail = {
                session.problem?.let { Problem(it) }
                val verb = if (state.toLimit) "Fit" else "Shrink"
                Actions {
                    PrimaryButton("$verb ${count(photos.size, "photo")}", {
                        options?.let { session.shrink(app, photos.toList(), it, state.together && photos.size > 1) }
                    }, enabled = options != null && photos.isNotEmpty())
                }
            },
        ) {
            ScrollingContentWide {
                val total = photos.sumOf { it.size }
                val (value, unit) = Sizes.split(total)
                Figure(value, unit, photos.singleOrNull()?.let { "${it.name} · ${it.dimensions.width} × ${it.dimensions.height}" } ?: "${photos.size} original photos", Modifier.padding(horizontal = Gutter))
                Spacer(Modifier.height(16.dp))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val slots = minOf(4, photos.size + 1)
                    val tile = ((maxWidth - Gutter * 2 - 10.dp * (slots - 1)) / slots).coerceIn(61.dp, 88.dp)
                    Tray(photos, picker.gallery, tile)
                }
                Spacer(Modifier.height(20.dp))
                Column(Modifier.padding(horizontal = Gutter)) { ShrinkSettings(state, options, app) }
            }
        }
    }
}

@Composable
private fun ScrollingContentWide(content: @Composable ColumnScope.() -> Unit) = LazyColumn(Modifier.fillMaxSize()) {
    item { Column(Modifier.fillMaxWidth().padding(top = 12.dp), content = content) }
}

@Composable
private fun ShrinkSettings(state: ShrinkState, options: PhotoOptions?, app: Application) {
    val lossless = state.format == PhotoFormat.Png
    Setting(if (state.fitting) "Apply the limit to" else "Size", if (state.toLimit || lossless) null else "${state.quality.roundToInt()}% quality") {
        if (!state.fitting) {
            Segmented(listOf(false to "Quality", true to "Under a limit"), state.toLimit, { state.toLimit = it })
        }
        if (state.toLimit) {
            val many = state.photos.size > 1
            if (many) {
                Segmented(listOf(false to "Each photo", true to "Together"), state.together, { state.together = it })
            }
            LimitChooser(state.limit, enabled = true) { value, _ -> state.limit = value }
            val problem = state.limit.problem ?: if (many && state.together && (state.limit.kb ?: 0) < state.photos.size)
                "Use at least 1 KB per photo, or remove a photo." else null
            val rule = if (many && state.together) "All ${state.photos.size} files together" else "Each file"
            Text(problem ?: "$rule will be under ${state.limit.capLabel}.",
                style = ExtraType.support, color = if (problem != null) MaterialTheme.colorScheme.error else quiet)
        } else {
            if (lossless) Text("PNG keeps every pixel, so quality doesn't apply.", style = ExtraType.support, color = quiet)
            else Slider(
                state.quality, { state.quality = it }, Modifier.semantics { contentDescription = "Quality" },
                valueRange = 30f..95f,
                colors = SliderDefaults.colors(inactiveTrackColor = control),
            )
            Estimate(state.photos.firstOrNull(), options, app)
        }
    }
    val exact = options?.resize as? Resize.Exact
    Setting("Dimensions", exact?.let { "${it.width} × ${it.height} px" }) {
        Segmented(Shape.entries.map { it to if (it == Shape.Original && state.toLimit) "Auto" else it.label }, state.shape, { state.shape = it })
        when (state.shape) {
            Shape.Original -> Unit
            Shape.Edge -> Presets(listOf(1080, 1600, 2048, 4096).map { it to "$it px" }, state.edge, { state.edge = it })
            Shape.Exact -> {
                val w = state.width.toLongOrNull()
                val h = state.height.toLongOrNull()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    NumberField(state.width, { state.width = it }, "Width", "px", Modifier.weight(1f))
                    NumberField(state.height, { state.height = it }, "Height", "px", Modifier.weight(1f))
                }
                Segmented(listOf(false to "Fit inside", true to "Crop to fill"), state.crop, { state.crop = it })
                val tooLarge = w != null && h != null && w * h > ShrinkState.MAX_EXACT
                Text(
                    when {
                        tooLarge -> "That's more than 24 megapixels. Use smaller numbers."
                        state.crop -> "Fills the shape and trims the edges evenly."
                        else -> "Keeps the full photo and adds white margins if needed."
                    },
                    style = ExtraType.support, color = if (tooLarge) MaterialTheme.colorScheme.error else quiet,
                )
            }
        }
    }
    Setting("Format") {
        Segmented(
            listOf(null to "Same", PhotoFormat.Jpeg to "JPG", PhotoFormat.Png to "PNG", PhotoFormat.WebP to "WebP"),
            state.format, { state.format = it },
        )
        if (state.format == null) Text("HEIC and other formats become JPG.", style = ExtraType.support, color = quiet)
    }
    SwitchRow("Remove details", "Location, camera and date", state.strip) { state.strip = it }
}

/** Encodes the first photo for real once the choices settle, instead of guessing. */
@Composable
private fun Estimate(photo: PhotoSource?, options: PhotoOptions?, app: Application) {
    if (photo == null || options == null) return
    val size by produceState<Long?>(null, photo, options) {
        value = null
        delay(350)
        value = withContext(Dispatchers.IO) {
            val trial = File(photo.file.path + ".trial")
            try {
                PhotoEngine.process(photo.file, options, trial, PhotoEngine.pixelBudget(app)) { ensureActive() }.bytes
            } catch (_: ToolException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            } finally {
                trial.delete()
            }
        }
    }
    val text = size?.let { listOfNotNull("${Sizes.format(photo.size)} to ${Sizes.format(it)}", Sizes.change(photo.size, it)).joinToString(" · ") } ?: "Measuring"
    Text("First photo: $text", style = ExtraType.support, color = quiet)
}

private class FittedPhoto(val index: Int, val source: PhotoSource, val file: File, val result: PhotoResult)

private fun ExtraSession.shrink(app: Application, photos: List<PhotoSource>, options: PhotoOptions, together: Boolean) =
    produce(if (options.rule is SizeRule.Under) "Fitting photos" else "Shrinking photos") { folder ->
    val budget = PhotoEngine.pixelBudget(app)
    val upload = (options.rule as? SizeRule.Under)?.let { UploadBudget(it.bytes, together, photos.size) }
    // A tiny original can donate unused space to a bigger photo. Restore the pick order for save and share.
    val order = if (upload?.together == true) photos.indices.sortedBy { photos[it].size } else photos.indices.toList()
    val made = order.mapIndexed { position, index ->
        step(position, photos.size)
        val photo = photos[index]
        val target = File(folder, "$index")
        val plan = if (upload == null) options else options.copy(rule = SizeRule.Under(upload.nextLimit()))
        val result = try { PhotoEngine.process(photo.file, plan, target, budget, ::check) }
        catch (error: ToolException) { throw ToolException("Photo ${index + 1}. ${error.message}", error) }
        upload?.record(target.length())
        FittedPhoto(index, photo, target, result)
    }.sortedBy { it.index }
    check(upload == null || upload.verified())
    step(photos.size, photos.size)
    val names = FileNames.unique(made.map { copy ->
        val stem = FileNames.stem(copy.source.name)
        val number = (copy.index + 1).toString().padStart(2, '0')
        val name = if (stem.length >= 7 && stem.all(Char::isDigit)) "Photo $number" else "$stem small"
        "$name.${copy.result.format.extension}"
    })
    var limited = 0
    val files = made.zip(names) { copy, name ->
        val info = copy.result
        val renamed = File(folder, name)
        if (!copy.file.renameTo(renamed)) throw IOException("rename failed")
        if (options.resize == Resize.Original && options.rule is SizeRule.Quality && info.width < copy.source.dimensions.width) limited++
        val exact = if (upload == null) "" else " · ${exactBytes(info.bytes)}"
        OutputFile(renamed, name, info.format.mime, "${info.width} × ${info.height}$exact", exactSize = upload != null)
    }
    val note = when {
        upload?.together == true -> "Together · ${exactBytes(upload.used)}, under ${displayBytes(upload.limit)}."
        upload != null -> "Each file is under ${displayBytes(upload.limit)}."
        limited > 0 -> "${count(limited, "photo")} came out smaller to fit this phone’s memory."
        else -> null
    }
    Output(files, photos.sumOf { it.size }, note)
}

// Remove details

private class CleanState : Closeable {
    val photos = mutableStateListOf<PhotoSource>()
    override fun close() = photos.forEach(PhotoSource::close)
}

@Composable
internal fun CleanPhotosScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { CleanState() }
    val app = LocalContext.current.applicationContext as Application
    val picker = rememberPhotoPicker(session, many = true) { uris ->
        session.load("Reading details") { session.importPhotos(uris, this, readDetails = true, state.photos) }
    }
    ToolStages(
        entry, session, delivery, onBack,
        photoStart(state.photos.isNotEmpty(), "Shows what a photo says about you, then removes it.", session, picker), units = state.photos.size,
    ) {
        val photos = state.photos
        ToolFrame(
            entry.title, onBack,
            rail = {
                session.problem?.let { Problem(it) }
                Actions(
                    secondary = { QuietButton("Add", picker.gallery, icon = Icons.Outlined.Add) },
                    primary = { PrimaryButton("Clean ${count(photos.size, "photo")}", { session.clean(app, photos.toList()) }) },
                )
            },
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Gutter)) {
                item(key = "figure") {
                    val found = photos.sumOf { it.details.size }
                    Figure("$found", if (found == 1) "detail" else "details", "in ${count(photos.size, "photo")}", Modifier.padding(top = 12.dp, bottom = 8.dp))
                    if (Build.VERSION.SDK_INT >= 29 && photos.any { photo -> photo.details.none { it.label == "Location" } }) {
                        Text(
                            "Android can hide a photo's location from apps, so it may not be listed. Cleaned copies never contain it.",
                            style = ExtraType.support, color = quiet,
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                }
                items(photos, key = { it.file.path }) { photo ->
                    Column(Modifier.animateItem()) {
                        Hairline()
                        Box(Modifier.padding(vertical = 16.dp)) {
                            Thumbnail(photo, Modifier.size(72.dp))
                            Column(Modifier.fillMaxWidth().padding(start = 88.dp).heightIn(min = 72.dp)) {
                                Text(photo.name, Modifier.padding(end = 40.dp), style = ExtraType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (photo.details.isEmpty()) Text("Nothing found", style = ExtraType.support, color = quiet)
                                photo.details.forEach { detail ->
                                    if (largeText) Column(Modifier.padding(top = 6.dp).semantics(mergeDescendants = true) {}) {
                                        Text(detail.label, style = ExtraType.support, color = quiet)
                                        Text(detail.value, style = ExtraType.support)
                                    } else Row(Modifier.padding(top = 6.dp).semantics(mergeDescendants = true) {}) {
                                        Text(detail.label, Modifier.weight(0.4f), style = ExtraType.support, color = quiet)
                                        Text(detail.value, Modifier.weight(0.6f), style = ExtraType.support, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            RemoveMark(photo.name, { photos.remove(photo); photo.close() }, Modifier.align(Alignment.TopEnd))
                        }
                    }
                }
            }
        }
    }
}

private fun ExtraSession.clean(app: Application, photos: List<PhotoSource>) = produce("Removing details") { folder ->
    val budget = PhotoEngine.pixelBudget(app)
    var converted = 0
    val made = photos.mapIndexed { index, photo ->
        step(index, photos.size)
        val target = File(folder, "$index")
        val format = PhotoEngine.clean(photo.file, target, budget)
        if (PhotoEngine.formatOf(photo.file) != format) converted++
        val left = PhotoEngine.details(target)
        if (left.isNotEmpty()) throw ToolException("Pocket couldn't remove everything from ${photo.name}. No copy was saved.")
        target to format
    }
    step(photos.size, photos.size)
    val names = FileNames.unique(made.zip(photos) { (_, format), photo -> "${FileNames.stem(photo.name)} clean.${format.extension}" })
    val files = made.zip(names) { (file, format), name ->
        val renamed = File(folder, name)
        if (!file.renameTo(renamed)) throw IOException("rename failed")
        OutputFile(renamed, name, format.mime, "No details left")
    }
    Output(files, note = if (converted > 0) "${count(converted, "photo")} became JPG, because the original format can't be cleaned in place." else null)
}

// Images to PDF

private class BookState : Closeable {
    val photos = mutableStateListOf<PhotoSource>()
    var paper: PaperSize? by mutableStateOf(PaperSize.A4)
    var margin by mutableStateOf(false)
    var compact by mutableStateOf(false)
    override fun close() = photos.forEach(PhotoSource::close)
}

@Composable
internal fun ImagesToPdfScreen(entry: ExtraTool, session: ExtraSession, delivery: Delivery, onBack: () -> Unit) {
    val state = session.state { BookState() }
    val app = LocalContext.current.applicationContext as Application
    val picker = rememberPhotoPicker(session, many = true) { uris ->
        session.load("Opening") { session.importPhotos(uris, this, readDetails = false, state.photos) }
    }
    val photos = state.photos
    ToolStages(
        entry, session, delivery, onBack,
        photoStart(photos.isNotEmpty(), "Puts one photo on each page, in your order.", session, picker), units = photos.size,
    ) {
        val reorder = rememberReorder(canMove = { it != "head" && it != "options" }) { from, to ->
            photos.move(photos.indexOfFirst { it.file.path == from }, photos.indexOfFirst { it.file.path == to })
        }
        ToolFrame(
            entry.title, onBack,
            rail = {
                session.problem?.let { Problem(it) }
                Segmented(listOf(PaperSize.A4 to "A4", PaperSize.Letter to "Letter", null to "Photo shape"), state.paper, { state.paper = it })
                Actions(
                    secondary = { QuietButton("Add", picker.gallery, icon = Icons.Outlined.Add) },
                    primary = { PrimaryButton("Make PDF", { session.bind(app, photos.toList(), state.paper, state.margin, state.compact) }) },
                )
            },
        ) {
            LazyVerticalGrid(
                GridCells.Adaptive(96.dp), Modifier.fillMaxSize(), reorder.grid,
                contentPadding = PaddingValues(start = Gutter, end = Gutter, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "head") {
                    Figure("${photos.size}", if (photos.size == 1) "page" else "pages", Sizes.format(photos.sumOf { it.size }), Modifier.padding(top = 12.dp, bottom = 8.dp))
                }
                itemsIndexed(photos, key = { _, photo -> photo.file.path }) { index, photo ->
                    val key = photo.file.path
                    Box(
                        Modifier.reorderable(reorder, key).aspectRatio(0.72f).clip(RoundedCornerShape(10.dp)).background(control)
                            .dragHandle(reorder, key, immediate = false).moveActions(index, photos.size) { photos.move(index, it) }
                            .semantics { contentDescription = "Page ${index + 1}, ${photo.name}" },
                    ) {
                        Thumbnail(photo, Modifier.fillMaxSize())
                        OrderMark(index + 1, false, Modifier.align(Alignment.BottomStart).padding(6.dp))
                        RemoveMark(photo.name, { photos.remove(photo); photo.close() }, Modifier.align(Alignment.TopEnd))
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }, key = "options") {
                    Column(Modifier.padding(top = 12.dp)) {
                        SwitchRow("White margin", null, state.margin) { state.margin = it }
                        SwitchRow("Smaller file", "Lowers photo quality for easier sending", state.compact) { state.compact = it }
                    }
                }
            }
        }
    }
}

private fun ExtraSession.bind(app: Application, photos: List<PhotoSource>, paper: PaperSize?, margin: Boolean, compact: Boolean) =
    produce("Making pages") { folder ->
        val budget = PhotoEngine.pixelBudget(app)
        val name = FileNames.stem(photos[0].name) + ".pdf"
        val target = File(folder, name)
        val page = newInputFile("jpg")
        try {
            PdfOps.fromPhotos(photos.size, target, paper, if (margin) 28.0 else 0.0, this) { index ->
                PhotoEngine.page(photos[index].file, page, compact, budget)
            }
        } finally {
            page.delete()
        }
        Output(listOf(OutputFile(target, name, "application/pdf", count(photos.size, "page"))))
    }
