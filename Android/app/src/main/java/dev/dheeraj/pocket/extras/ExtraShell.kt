package dev.dheeraj.pocket.extras

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.UploadSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Hosts one file tool. See [ExtraTools] for the ids.
 *
 * [onSaved] runs once per saved file, after its bytes are written, with the document and its display name.
 */
@Composable
fun ExtraScreen(tool: String, onBack: () -> Unit, onSaved: (Uri, String) -> Unit,
                sources: List<Uri> = emptyList(), link: String? = null, setup: UploadSetup? = null) {
    val found = ExtraTools.find(tool)
    val entry = if (setup?.kb != null && tool == ExtraTools.PHOTO_COMPRESS) found?.copy(title = "Fit to size") else found
    if (entry == null) {
        ToolFrame("Tool not found", onBack, rail = { Actions { PrimaryButton("Go back", onBack) } }) {
            Box(Modifier.padding(horizontal = Gutter)) { Problem("This version of Pocket doesn't have that tool.") }
        }
        return
    }
    val session = viewModel<ExtraSession>(key = "extras:$tool")
    session.supply(sources)
    val activity = LocalContext.current.activity()
    DisposableEffect(session) {
        onDispose { if (activity?.isChangingConfigurations != true) session.reset() }
    }
    val savedCallback by rememberUpdatedState(onSaved)
    val delivery = rememberDelivery(session) { uri, name -> savedCallback(uri, name) }

    BackHandler(session.work != Work.Idle) {
        if (session.work is Work.Running) session.cancel() else session.edit()
    }
    session.passwordRequest?.let { PasswordDialog(it) }

    when (tool) {
        ExtraTools.PDF_MERGE -> MergeScreen(entry, session, delivery, onBack)
        ExtraTools.PDF_SIGN -> SignatureScreen(entry, session, delivery, onBack)
        ExtraTools.PDF_SPLIT -> SplitScreen(entry, session, delivery, onBack)
        ExtraTools.PDF_ORGANIZE -> OrganizeScreen(entry, session, delivery, onBack)
        ExtraTools.PDF_COMPRESS -> CompressPdfScreen(entry, session, delivery, onBack, setup?.kb)
        ExtraTools.PDF_TO_IMAGES -> PdfToImagesScreen(entry, session, delivery, onBack)
        ExtraTools.IMAGES_TO_PDF -> ImagesToPdfScreen(entry, session, delivery, onBack)
        ExtraTools.PDF_PASSWORD -> PdfPasswordScreen(entry, session, delivery, onBack)
        ExtraTools.PHOTO_COMPRESS -> ShrinkPhotosScreen(entry, session, delivery, onBack, setup)
        ExtraTools.STITCH -> StitchScreen(entry, session, delivery, onBack)
        ExtraTools.REDACT -> RedactScreen(entry, session, delivery, onBack)
        ExtraTools.PHOTO_CLEAN -> CleanPhotosScreen(entry, session, delivery, onBack)
        ExtraTools.QR_CREATE -> CreateCodeScreen(entry, session, delivery, onBack, link)
        ExtraTools.QR_READ -> ReadCodeScreen(entry, session, onBack)
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * The frame every tool shares: nothing picked yet, working, finished, or [editor] in between.
 * [units] is the number of pages or photos in the job, so the gauge can give each its own mark.
 */
@Composable
internal fun ToolStages(
    entry: ExtraTool,
    session: ExtraSession,
    delivery: Delivery,
    onBack: () -> Unit,
    empty: (@Composable () -> Unit)?,
    units: Int? = null,
    editor: @Composable () -> Unit,
) {
    when (val work = session.work) {
        is Work.Running -> ToolFrame(
            entry.title, session::cancel,
            rail = { Actions(primary = {}, secondary = { QuietButton("Cancel", session::cancel) }) },
        ) { WorkPane(work, units) }
        is Work.Finished -> ResultScreen(entry, session, work, delivery, onBack)
        Work.Idle -> if (empty != null) ToolFrame(entry.title, onBack) { empty() } else editor()
    }
}

/** The first thing a tool shows: its subject, what it does, and the way in. */
@Composable
internal fun ColumnScope.EmptyTool(subject: Subject, fact: String, session: ExtraSession, actions: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val short = maxHeight < 380.dp
        Column(Modifier.fillMaxSize().then(if (short) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
            SubjectArt(subject, Modifier.fillMaxWidth().then(if (short) Modifier.height(160.dp) else Modifier.weight(1f)))
            Column(Modifier.fillMaxWidth().padding(horizontal = Gutter).padding(bottom = 16.dp), Arrangement.spacedBy(24.dp)) {
                session.problem?.let { Problem(it) }
                Text(fact, Modifier.widthIn(max = 320.dp), style = ExtraType.title.copy(fontWeight = FontWeight.Medium))
                actions()
            }
        }
    }
}

// Picking

/** Opens Android's document picker for PDFs. */
@Composable
internal fun rememberPdfPicker(session: ExtraSession, many: Boolean, onPick: (List<Uri>) -> Unit): () -> Unit {
    val current by rememberUpdatedState(onPick)
    LaunchedEffect(session) { session.consume(many, current) }
    val types = arrayOf("application/pdf")
    val several = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) current(it)
    }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) current(listOf(it))
    }
    return { session.launching { if (many) several.launch(types) else single.launch(types) } }
}

internal class PhotoPicker(val gallery: () -> Unit, val files: () -> Unit)

/** The system photo picker, and the document picker for photos kept elsewhere. Neither needs a permission. */
@Composable
internal fun rememberPhotoPicker(session: ExtraSession, many: Boolean, onPick: (List<Uri>) -> Unit): PhotoPicker {
    val current by rememberUpdatedState(onPick)
    LaunchedEffect(session) { session.consume(many, current) }
    val images = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
    val several = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) {
        if (it.isNotEmpty()) current(it)
    }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        if (it != null) current(listOf(it))
    }
    val severalFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) current(it)
    }
    val singleFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) current(listOf(it))
    }
    return PhotoPicker(
        gallery = { session.launching { if (many) several.launch(images) else single.launch(images) } },
        files = { session.launching { (if (many) severalFiles.launch(arrayOf("image/*")) else singleFile.launch(arrayOf("image/*"))) } },
    )
}

@Composable
internal fun PhotoPickerActions(picker: PhotoPicker, label: String) = Actions(
    secondary = { QuietButton("Files", picker.files, icon = Icons.Outlined.FolderOpen) },
    primary = { PrimaryButton(label, picker.gallery) },
)

private inline fun ExtraSession.launching(block: () -> Unit) {
    problem = null
    try {
        block()
    } catch (_: ActivityNotFoundException) {
        problem = "This phone has no app that can do that."
    }
}

// Delivering

internal class Delivery(val save: () -> Unit, val share: () -> Unit)

private class CreateNamed : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second).putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

@Composable
internal fun rememberDelivery(session: ExtraSession, onSaved: (Uri, String) -> Unit): Delivery {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var preparing by remember { mutableStateOf(false) }
    DisposableEffect(session) {
        pending?.let(session::expectPicker)
        onDispose { }
    }
    fun deliver(uri: Uri?, tree: Boolean) {
        val id = pending ?: return
        pending = null
        session.finishPicker(id, uri, tree, onSaved)
    }
    val file = rememberLauncherForActivityResult(CreateNamed()) { deliver(it, false) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { deliver(it, true) }
    return Delivery(
        save = {
            val files = (session.work as? Work.Finished)?.output?.files.orEmpty()
            if (!preparing && pending == null && files.isNotEmpty()) scope.launch {
                preparing = true
                try {
                    pending = session.preparePicker() ?: return@launch
                    if (files.size == 1) file.launch(files[0].name to files[0].mime) else folder.launch(null)
                } catch (stop: kotlinx.coroutines.CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    deliver(null, files.size > 1)
                    session.problem = "Can’t open a save location. Try sharing instead."
                } finally {
                    preparing = false
                }
            }
        },
        share = {
            (session.work as? Work.Finished)?.output?.let { output ->
                val links = session.shareLinks(output)
                if (links == null) session.problem = "Save the file first, then share it from where you saved it."
                else session.launching { context.startActivity(shareIntent(links, output.files)) }
            }
        },
    )
}

private fun shareIntent(links: List<Uri>, files: List<OutputFile>): Intent {
    val types = files.map { it.mime }.distinct()
    val type = types.singleOrNull() ?: if (types.all { it.startsWith("image/") }) "image/*" else "*/*"
    val intent = if (links.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, links[0])
    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(links))
    intent.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // The permission travels with the clip, which the share sheet needs for its own preview too.
    intent.clipData = ClipData(files[0].name, types.toTypedArray(), ClipData.Item(links[0])).apply {
        links.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    return Intent.createChooser(intent, null)
}

@Composable
private fun ResultScreen(entry: ExtraTool, session: ExtraSession, work: Work.Finished, delivery: Delivery, onBack: () -> Unit) {
    val output = work.output
    val total = output.files.sumOf { it.size }
    ToolFrame(
        entry.title, session::edit,
        rail = {
            session.problem?.let { Problem(it) }
            if (work.saved != null) SavedLine(work.saved)
            work.uri?.let { dev.dheeraj.pocket.ui.NextFileButton(it) }
            Actions(
                secondary = { QuietButton("Share", delivery.share, icon = Icons.Outlined.Share) },
                primary = {
                    if (work.saved != null) PrimaryButton("Done", onBack)
                    else PrimaryButton(if (output.files.size == 1) "Save" else "Save ${output.files.size} files", delivery.save)
                },
            )
        },
    ) {
        val single = output.files.singleOrNull()
        val picture = if (single != null) rememberPreview(single, 1080) else null
        var inspect by remember(output) { mutableStateOf<OutputFile?>(null) }
        val exact = output.files.all { it.exactSize }
        inspect?.let { current ->
            Dialog({ inspect = null }, DialogProperties(usePlatformDefaultWidth = false)) {
                androidx.compose.runtime.key(current) {
                    val proof = rememberPreview(current, if (current.mime == "application/pdf") 1600 else 4096) ?: picture
                    androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().padding(12.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Pinch to zoom", Modifier.weight(1f), color = quiet, style = ExtraType.support)
                                TextButton({ inspect = null }) { Text("Done") }
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                if (proof != null) {
                                    MarkupSurface(proof, "Inspect output", Modifier.fillMaxSize(),
                                        start = { _, _ -> null }, readOnly = true) { }
                                } else Text(current.name, style = ExtraType.support)
                            }
                            if (output.files.size > 1) {
                                val index = output.files.indexOf(current)
                                FileLines(current, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    TextButton({ inspect = output.files[index - 1] }, enabled = index > 0) { Text("Previous") }
                                    Text("${index + 1} of ${output.files.size}", style = ExtraType.support, color = quiet)
                                    TextButton({ inspect = output.files[index + 1] }, enabled = index < output.files.lastIndex) { Text("Next") }
                                }
                            }
                        }
                    }
                }
            }
        }
        val summary = @Composable {
            Column(Modifier.fillMaxWidth()) {
                Spacer(Modifier.height(12.dp))
                val (value, unit) = if (exact) {
                    val measured = dev.dheeraj.pocket.fit.displayBytes(total)
                    measured.substringBefore(' ') to measured.substringAfter(' ')
                } else Sizes.split(total)
                if (output.before != null) {
                    Figure(value, unit, listOfNotNull("was ${Sizes.format(output.before)}", Sizes.change(output.before, total)).joinToString(" · "))
                    Spacer(Modifier.height(16.dp))
                    Gauge((total.toFloat() / maxOf(output.before, 1)).coerceIn(0f, 1f), Modifier.fillMaxWidth())
                } else if (output.files.size > 1) {
                    Figure("${output.files.size}", "files", Sizes.format(total))
                } else {
                    Figure(value, unit, null)
                }
                output.note?.let {
                    Spacer(Modifier.height(16.dp))
                    Text(it, style = ExtraType.support, color = quiet)
                }
                Spacer(Modifier.height(24.dp))
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (single != null && picture != null && maxHeight > 402.dp && !largeText) {
                // One file gets the space, so people can check it before saving.
                Column(Modifier.fillMaxSize().padding(horizontal = Gutter)) {
                    summary()
                    Box(Modifier.weight(1f).fillMaxWidth().clip(TileShape).background(MaterialTheme.colorScheme.surfaceContainer)
                        .clickable(onClickLabel = "Inspect output") { inspect = single }, contentAlignment = Alignment.Center) {
                        Image(
                            picture.asImageBitmap(), "First look at the new file",
                            Modifier.fillMaxSize().padding(6.dp), contentScale = ContentScale.Fit,
                        )
                        Icon(Icons.Outlined.ZoomIn, "Zoom in", Modifier.align(Alignment.BottomEnd).padding(9.dp)
                            .background(MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.CircleShape).padding(8.dp))
                    }
                    FileLines(single, Modifier.padding(top = 16.dp))
                }
            } else {
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = Gutter)) {
                    item { summary() }
                    items(output.files) { file ->
                        Hairline()
                        val preview = rememberPreview(file, 168)
                        Row(Modifier.fillMaxWidth().then(if (preview != null) Modifier.clickable(onClickLabel = "Inspect ${file.name}") {
                            inspect = file
                        } else Modifier).padding(vertical = 12.dp), Arrangement.spacedBy(13.dp), Alignment.CenterVertically) {
                            Picture(preview, null, Modifier.size(56.dp))
                            FileLines(file, Modifier.weight(1f))
                            if (preview != null) Icon(Icons.Outlined.ZoomIn, null, Modifier.size(20.dp), tint = quiet)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileLines(file: OutputFile, modifier: Modifier) = Column(modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(file.name, Modifier.weight(1f), style = ExtraType.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (file.exactSize) Text(dev.dheeraj.pocket.fit.displayBytes(file.size), style = ExtraType.support, color = quiet)
    }
    Text(
        if (file.exactSize) file.detail else listOf(file.detail, Sizes.format(file.size)).filter(String::isNotEmpty).joinToString(" · "),
        style = ExtraType.support, color = quiet,
    )
}

@Composable
internal fun SavedLine(text: String) = Row(
    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
) {
    Icon(Icons.Outlined.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
    Text(text, style = ExtraType.support, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** Null while it loads, and for files that can't be drawn, such as a PDF with a password. */
@Composable
private fun rememberPreview(file: OutputFile, edge: Int): Bitmap? {
    val picture by produceState<Bitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            when (file.mime) {
                "application/pdf" -> PagePreviews(file.file).use { it.page(file.page, edge) }
                "image/svg+xml" -> null
                else -> PhotoEngine.preview(file.file, edge)
            }
        }
    }
    return picture
}

/** A picture on a quiet tile, which also stands in while it loads. */
@Composable
internal fun Picture(bitmap: Bitmap?, description: String?, modifier: Modifier, scale: ContentScale = ContentScale.Crop) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(control)) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), description, Modifier.fillMaxSize(), contentScale = scale)
    }
}

@Composable
private fun PasswordDialog(request: PasswordRequest) {
    var password by remember(request) { mutableStateOf("") }
    val submit = { if (password.isNotEmpty()) request.answer.complete(password) }
    AlertDialog(
        onDismissRequest = { request.answer.complete(null) },
        title = { Text(request.fileName, style = ExtraType.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(request.reason.message, style = ExtraType.support)
                PasswordField(password, { password = it }, "Password", ImeAction.Done) { submit() }
            }
        },
        confirmButton = { TextButton({ submit() }, enabled = password.isNotEmpty()) { Text("Open") } },
        dismissButton = { TextButton({ request.answer.complete(null) }) { Text("Skip") } },
    )
}

@Composable
internal fun PasswordField(
    value: String, onChange: (String) -> Unit, label: String, action: ImeAction, error: String? = null, onDone: () -> Unit = {},
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = TileShape,
        textStyle = ExtraType.label, isError = error != null, supportingText = error?.let { { Text(it) } },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = action),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        trailingIcon = {
            IconButton({ visible = !visible }) {
                Icon(
                    if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    if (visible) "Hide password" else "Show password",
                )
            }
        },
    )
}
