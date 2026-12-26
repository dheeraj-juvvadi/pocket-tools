package dev.dheeraj.pocket.video

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.Header
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.PlayBadge
import dev.dheeraj.pocket.ui.artName
import dev.dheeraj.pocket.ui.openFile
import dev.dheeraj.pocket.ui.openIcon
import dev.dheeraj.pocket.ui.openLabel

@Composable
fun VideoScreen(id: String, onBack: () -> Unit, onSaved: (Uri, String) -> Unit, initial: Uri? = null) {
    val context = LocalContext.current
    val model: VideoModel = viewModel(key = id) {
        VideoModel(context.applicationContext as Application, requireNotNull(VideoTool.of(id)))
    }
    val before = rememberSaveable(id, saver = Saver(save = { _: Bundle -> model.bookmark() }, restore = { it })) { Bundle() }
    // Registration below may synchronously deliver a pending CreateDocument result after process
    // death. Begin restoring the source first, so save() waits for it instead of discarding the result.
    DisposableEffect(model, initial) {
        model.start(initial, before)
        onDispose { }
    }
    val open = model.editing
    val saved = model.saved
    val progress = model.progress
    val output = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) it.data?.data?.let(model::save)
    }
    val input = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            model.open(uri)
        }
    }
    val choose: () -> Unit = {
        open?.player?.pause()
        runCatching { input.launch(arrayOf("video/*")) }.onFailure { model.complain("No video picker is available.") }
    }
    val save: () -> Unit = {
        open?.player?.pause()
        runCatching {
            output.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = model.suggestedMime()
                putExtra(Intent.EXTRA_TITLE, model.suggestedName())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            })
        }.onFailure { model.complain("No file picker is available to save your copy.") }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { model.editing?.player?.pause() }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val leave: () -> Unit = {
        when {
            progress != null -> confirm = true
            saved != null -> model.backToEditing()
            else -> onBack()
        }
    }
    BackHandler { leave() }
    if (confirm && progress != null) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Stop saving?") },
        text = { Text("The unfinished copy will be discarded. Your original stays as it is.") },
        confirmButton = { TextButton({ confirm = false; model.stop() }) { Text("Stop") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Keep saving") } }
    )
    LaunchedEffect(saved, progress == null) {
        if (progress == null) confirm = false
        model.report(onSaved)
    }
    Column(Modifier.fillMaxSize()) {
        Header(model.tool.title, leave) {
            if (open != null && saved == null && progress == null)
                IconButton(choose) { Icon(Icons.Outlined.VideoLibrary, "Choose another video") }
        }
        val c = MaterialTheme.colorScheme
        model.note?.let { note ->
            Row(Modifier.padding(horizontal = 18.dp, vertical = 4.dp).fillMaxWidth()
                .background(if (note.wrong) c.errorContainer else c.surfaceContainer, RoundedCornerShape(18.dp))
                .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(note.text, color = if (note.wrong) c.onErrorContainer else c.onSurface,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                IconButton(model::dismissNote) { Icon(Icons.Outlined.Close, "Dismiss") }
            }
        }
        when {
            saved != null -> Finished(saved, model::backToEditing, onBack)
            progress != null -> Centre {
                PocketArt(if (model.tool == VideoTool.Audio) "audio" else "video", Modifier.size(108.dp))
                Text("Saving " + (progress * 100).toInt() + "%", style = MaterialTheme.typography.headlineMedium)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(.7f))
                TextButton({ confirm = true }) { Text("Stop") }
            }
            model.opening -> Centre {
                CircularProgressIndicator()
                Text("Opening video", style = MaterialTheme.typography.titleLarge)
            }
            open != null -> key(open) { Workbench(open, model, save) }
            else -> Centre {
                val artwork = when (model.tool) {
                    VideoTool.Audio -> "audio"
                    VideoTool.Frame -> "photo"
                    else -> "video"
                }
                PocketArt(artwork, Modifier.size(157.dp).clip(RoundedCornerShape(36.dp)).clickable(onClick = choose))
                Text(when (model.tool) {
                    VideoTool.Trim -> "Keep the best bit"
                    VideoTool.Frame -> "Find the moment"
                    VideoTool.Audio -> "Just the sound"
                    VideoTool.Mute -> "A silent copy"
                }, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                Text(model.tool.fact, color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 330.dp))
                Button(choose, Modifier.padding(top = 12.dp).heightIn(min = 54.dp)) {
                    Icon(Icons.Outlined.VideoLibrary, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Choose video")
                }
            }
        }
    }
}

@Composable
private fun Centre(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content)
    }
}

@Composable
private fun Finished(done: Saved, edit: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val file = remember(done) { PocketFile(done.uri, done.name, done.mime, System.currentTimeMillis()) }
    val view = { context.openFile(file) }
    Centre {
        Box(Modifier.widthIn(max = 330.dp).heightIn(max = 260.dp).clip(RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = view).semantics { contentDescription = file.openLabel + " " + file.name },
            contentAlignment = Alignment.Center) {
            if (done.poster != null) Image(done.poster.asImageBitmap(), null)
            else PocketArt(file.artName(), Modifier.size(140.dp))
            if (done.mime.startsWith("video/")) PlayBadge()
        }
        Text("Copy saved", style = MaterialTheme.typography.headlineMedium)
        Text(done.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(listOf(done.facts, Bytes.format(done.bytes)).filter { it.isNotBlank() }.joinToString("  ·  "),
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(view, Modifier.heightIn(min = 50.dp)) {
                Icon(file.openIcon, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(file.openLabel)
            }
            Button({ context.openFile(file, true) }, Modifier.heightIn(min = 50.dp)) {
                Icon(Icons.Outlined.Share, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Share")
            }
        }
        if (!done.mime.startsWith("audio/")) dev.dheeraj.pocket.ui.NextFileButton(done.uri)
        Row { TextButton(edit) { Text("Keep editing") }; TextButton(close) { Text("Done") } }
    }
}
