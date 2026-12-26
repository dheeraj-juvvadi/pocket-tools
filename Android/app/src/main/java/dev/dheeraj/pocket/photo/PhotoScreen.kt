package dev.dheeraj.pocket.photo

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Filter
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.ui.Header

private enum class PhotoDialog { None, Export, SavePreset, Presets, Details, Leave, Replace }

/** Full editor surface. The host owns window insets and records successful saves in its library. */
@Composable
fun PhotoScreen(onBack: () -> Unit, onSaved: (Uri, String) -> Unit, initialUri: Uri? = null) {
    val editor: PhotoSession = viewModel()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val snackbars = remember { SnackbarHostState() }
    var dialog by rememberSaveable { mutableStateOf(PhotoDialog.None) }
    var launchedFile by rememberSaveable { mutableStateOf<String?>(null) }
    val before = rememberSaveable(saver = Saver(save = { _: PhotoBookmark -> editor.bookmark() }, restore = { it })) {
        PhotoBookmark()
    }
    // A recreated registry can deliver the save result as soon as the launcher registers.
    DisposableEffect(editor, initialUri) {
        editor.restore(before, initialUri)
        onDispose { }
    }

    fun leave() {
        if (editor.progress != null) return
        onBack()
    }

    fun requestBack() {
        when {
            editor.progress != null -> Unit
            editor.focused -> editor.setFocus(false)
            editor.before -> editor.before = false
            editor.dirty -> dialog = PhotoDialog.Leave
            else -> leave()
        }
    }

    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(editor::open)
    }
    fun openFiles() {
        try { files.launch(arrayOf("image/*")) }
        catch (_: Exception) { editor.error = "No file picker is available." }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(editor::open)
    }
    fun choosePhoto() {
        try { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        catch (_: Exception) { openFiles() }
    }

    val contract = remember(editor.options.format) { ActivityResultContracts.CreateDocument(editor.options.format.mime) }
    val destination = rememberLauncherForActivityResult(contract) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // A provider may only grant access for the current session.
            }
        }
        editor.finishSave(uri)
    }

    LaunchedEffect(editor.prepared?.id) {
        val copy = editor.prepared ?: return@LaunchedEffect
        if (launchedFile == copy.id) return@LaunchedEffect
        launchedFile = copy.id
        try {
            destination.launch(copy.name)
        } catch (_: Exception) {
            editor.finishSave(null)
            editor.error = "No save location is available."
        }
    }
    LaunchedEffect(initialUri) { editor.start(initialUri, ::choosePhoto) }
    DisposableEffect(editor, activity) {
        onDispose {
            if (activity?.isChangingConfigurations != true && editor.progress == null) editor.close()
        }
    }
    LaunchedEffect(editor.error) {
        if (editor.source != null) editor.error?.let { message ->
            snackbars.showSnackbar(message, withDismissAction = true)
            editor.error = null
        }
    }
    LaunchedEffect(editor.result) { editor.deliverResult(onSaved) }
    BackHandler(onBack = ::requestBack)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                if (editor.source == null) {
                    Header("Photo editor", ::requestBack)
                    PhotoEntry(editor.loading, editor.error, ::choosePhoto, ::openFiles)
                } else {
                    if (!editor.focused) {
                        PhotoBar(editor, ::requestBack, onReplace = {
                            if (editor.dirty) dialog = PhotoDialog.Replace else choosePhoto()
                        }, onDialog = { dialog = it })
                    }
                    if (editor.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    key(editor.source) {
                        EditorLayout(editor, onSave = { dialog = PhotoDialog.SavePreset },
                            onPresets = { dialog = PhotoDialog.Presets }, onDetails = { dialog = PhotoDialog.Details })
                    }
                }
            }
            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter))
        }
    }

    val dismiss = { dialog = PhotoDialog.None }
    when (dialog) {
        PhotoDialog.Leave, PhotoDialog.Replace -> {
            val replacing = dialog == PhotoDialog.Replace
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("Discard unsaved edits?") },
                text = { Text("Your original photo stays unchanged.") },
                dismissButton = { TextButton(onClick = dismiss) { Text("Keep editing") } },
                confirmButton = {
                    TextButton(onClick = {
                        dismiss()
                        if (replacing) choosePhoto() else leave()
                    }) { Text("Discard") }
                }
            )
        }
        PhotoDialog.SavePreset -> SavePresetDialog(editor, dismiss)
        PhotoDialog.Presets -> PresetSheet(editor, dismiss)
        PhotoDialog.Details -> PhotoDetailsSheet(editor, dismiss)
        PhotoDialog.Export -> ExportPhotoSheet(editor, dismiss) {
            dismiss()
            editor.prepareSave()
        }
        PhotoDialog.None -> Unit
    }
    editor.progress?.let { ExportStatus(editor, it) }
    editor.result?.let { PhotoResultSheet(editor, it, onDismiss = { editor.result = null }, onDone = ::leave) }
}

@Composable
private fun EditorLayout(
    editor: PhotoSession, onSave: () -> Unit, onPresets: () -> Unit, onDetails: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sideBySide = maxWidth >= 560.dp && maxWidth > maxHeight
        val panelWidth = (maxWidth * .44f).coerceIn(290.dp, 408.dp)
        val panelHeight = maxHeight * .62f
        val controlsScroll = rememberScrollState()
        LaunchedEffect(editor.tool) { controlsScroll.scrollTo(0) }
        if (sideBySide) {
            Row(Modifier.fillMaxSize()) {
                PhotoCanvas(editor, Modifier.fillMaxHeight().weight(1f))
                if (!editor.focused) Box(Modifier.width(panelWidth)
                    .fillMaxHeight().verticalScroll(controlsScroll), contentAlignment = Alignment.Center) {
                    PhotoControls(editor, onSave, onPresets, onDetails)
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                PhotoCanvas(editor, Modifier.fillMaxWidth().weight(1f))
                if (!editor.focused) PhotoControls(
                    editor, onSave, onPresets, onDetails, Modifier.fillMaxWidth()
                        .heightIn(max = panelHeight).verticalScroll(controlsScroll)
                )
            }
        }
    }
}

@Composable
private fun PhotoBar(
    editor: PhotoSession, onBack: () -> Unit, onReplace: () -> Unit,
    onDialog: (PhotoDialog) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 356.dp * scale
        val showExportText = maxWidth >= 290.dp * scale
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
            }
            if (!compact) {
                Text("Edit",
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge)
            } else Spacer(Modifier.weight(1f))
            IconButton(onClick = editor::undo, enabled = editor.canUndo && !editor.busy) {
                Icon(Icons.AutoMirrored.Outlined.Undo, "Undo")
            }
            IconButton(onClick = editor::redo, enabled = editor.canRedo && !editor.busy) {
                Icon(Icons.AutoMirrored.Outlined.Redo, "Redo")
            }
            if (showExportText) {
                Button(onClick = { onDialog(PhotoDialog.Export) }, enabled = !editor.busy,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(50)) {
                    Text("Export", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            } else {
                IconButton(onClick = { onDialog(PhotoDialog.Export) }, enabled = !editor.busy) {
                    Icon(Icons.Outlined.SaveAlt, "Export photo", tint = MaterialTheme.colorScheme.primary)
                }
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = !editor.busy) {
                    Icon(Icons.Outlined.MoreVert, "Photo options")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Full-screen preview") },
                        leadingIcon = { Icon(Icons.Outlined.Fullscreen, null) },
                        onClick = { menu = false; editor.setFocus(true) })
                    DropdownMenuItem(text = { Text("Open another photo") },
                        leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, null) },
                        onClick = { menu = false; onReplace() })
                    DropdownMenuItem(text = { Text(if (editor.showHistogram) "Hide histogram" else "Show histogram") },
                        leadingIcon = { Icon(Icons.Outlined.BarChart, null) },
                        onClick = { menu = false; editor.toggleHistogram() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Save preset") }, enabled = editor.recipe.grade != Grade(),
                        leadingIcon = { Icon(Icons.Outlined.Save, null) },
                        onClick = { menu = false; onDialog(PhotoDialog.SavePreset) })
                    DropdownMenuItem(text = { Text("My presets") }, enabled = editor.presets.isNotEmpty(),
                        leadingIcon = { Icon(Icons.Outlined.Filter, null) },
                        onClick = { menu = false; onDialog(PhotoDialog.Presets) })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Reset all edits") }, enabled = editor.recipe != PhotoRecipe(),
                        leadingIcon = { Icon(Icons.Outlined.SettingsBackupRestore, null) },
                        onClick = { menu = false; editor.change(PhotoRecipe()) })
                }
            }
        }
    }
}
