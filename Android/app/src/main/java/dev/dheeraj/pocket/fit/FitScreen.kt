package dev.dheeraj.pocket.fit

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.UploadSetup
import dev.dheeraj.pocket.ui.Header
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.ToolButton
import dev.dheeraj.pocket.ui.openFile
import kotlinx.coroutines.launch

@Composable
fun FitScreen(initial: Uri?, onBack: () -> Unit, onSaved: (Uri, String) -> Unit,
              setup: UploadSetup? = null, onSeveral: ((List<Uri>, UploadSetup) -> Unit)? = null) {
    val session: FitSession = viewModel()
    val scope = rememberCoroutineScope()
    val before = rememberSaveable(saver = Saver(save = { _: Bundle -> session.bookmark() }, restore = { it })) { Bundle() }
    DisposableEffect(session, initial) {
        session.restore(before, initial, setup)
        onDispose { }
    }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val snackbar = remember { SnackbarHostState() }
    val savedCallback = rememberUpdatedState(onSaved)
    val next by rememberUpdatedState(dev.dheeraj.pocket.ui.LocalNextAction.current)
    fun picked(result: List<Uri>) {
        val photos = result.distinct()
        when {
            photos.isEmpty() -> Unit
            photos.size == 1 && setup?.large != true -> session.open(photos.first())
            photos.size > 100 -> session.notice = "Choose up to 100 photos."
            onSeveral != null -> {
                val draft = session.draft
                val choice = if (setup?.large == true) setup else UploadSetup(
                    draft.kb ?: 100, draft.mb, setup?.together == true,
                    draft.w.takeIf { draft.exact }, draft.h.takeIf { draft.exact }, draft.framing == Framing.Crop,
                )
                onSeveral(photos, choice)
            }
            else -> session.notice = "Choose one photo."
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100), ::picked)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::picked)
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) {
        session.finishSave(it)
    }
    fun pickFile() {
        try { files.launch(arrayOf("image/*")) }
        catch (_: Exception) { session.notice = "The file picker is unavailable." }
    }
    fun choose() {
        focus.clearFocus()
        try { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        catch (_: Exception) { pickFile() }
    }
    fun save() {
        focus.clearFocus()
        scope.launch {
            val name = session.startSave() ?: return@launch
            try { destination.launch(name) }
            catch (_: Exception) {
                session.finishSave(null)
                session.notice = "Can’t open a save location. Try Share instead."
            }
        }
    }

    LaunchedEffect(initial) { session.start(initial, ::choose) }
    val notice = session.notice
    LaunchedEffect(notice) {
        notice?.let {
            snackbar.showSnackbar(it, withDismissAction = true)
            if (session.notice == it) session.notice = null
        }
    }
    val shared = session.shared
    LaunchedEffect(shared) {
        shared?.let { uri ->
            session.shared = null
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("JPEG copy", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "Share JPEG"))
            } catch (_: Exception) {
                session.notice = "Sharing isn’t available. Try saving a copy."
            }
        }
    }
    val completion = session.saved
    LaunchedEffect(completion) {
        completion?.let { saved ->
            saved.report(savedCallback.value)
            if (snackbar.showSnackbar("Saved ${saved.name}", actionLabel = "Open",
                    withDismissAction = true) == SnackbarResult.ActionPerformed) {
                context.openFile(PocketFile(saved.uri, saved.name, "image/jpeg", 0L))
            }
            if (session.saved === saved) session.saved = null
        }
    }

    BackHandler(enabled = session.writing) { session.notice = "Finishing your copy…" }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Header("Fit to size", { if (!session.writing) onBack() }) {
                    if (session.input != null) {
                        TextButton(onClick = ::choose, enabled = !session.loading && !session.writing) {
                            Text("Change")
                        }
                    }
                }
                if (session.input == null) FitEntry(session, ::choose, ::pickFile)
                else FitWorkspace(session, ::save)
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)) { data ->
                val saved = session.saved
                val use = next
                if (saved == null || use == null || data.visuals.actionLabel == null) Snackbar(data)
                else {
                    val ink = MaterialTheme.colorScheme.inverseOnSurface
                    Snackbar(modifier = Modifier.padding(12.dp), actionOnNewLine = true, dismissAction = {
                        IconButton(data::dismiss) { Icon(Icons.Outlined.Close, "Dismiss", tint = ink) }
                    }, action = {
                        Row {
                            TextButton({ data.dismiss(); use(saved.uri) }) { Text("More tools", color = ink) }
                            TextButton(data::performAction) { Text("Open", color = ink) }
                        }
                    }) {
                        Text(data.visuals.message, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun FitEntry(session: FitSession, choose: () -> Unit, files: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 398.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            PocketArt("photo", Modifier.size(172.dp))
            Text(when {
                session.writing -> "Saving copy"
                session.loading -> "Opening photo"
                else -> "Photos for a form"
            },
                style = MaterialTheme.typography.headlineLarge, color = colors.primary, textAlign = TextAlign.Center)
            if (session.loading || session.writing) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Text(session.problem ?: "Choose a photo or a set. Save new copies under your KB or MB limit.",
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                    color = if (session.problem == null) colors.onSurfaceVariant else colors.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                ToolButton("Choose photos", Icons.Outlined.PhotoLibrary, choose, Modifier.fillMaxWidth())
                TextButton(onClick = files, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Outlined.FolderOpen, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Browse files")
                }
            }
        }
    }
}

@Composable
private fun FitWorkspace(session: FitSession, save: () -> Unit) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp && maxHeight >= 360.dp
        val inline = maxHeight < 380.dp
        val previewWidth = (maxWidth * .38f).coerceAtMost(288.dp)
        val scroll = rememberScrollState()
        val compact = maxWidth < 322.dp * LocalDensity.current.fontScale
        val actions: @Composable () -> Unit = {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    enabled = session.ready, onClick = { focus.clearFocus(); session.share() },
                    shape = RoundedCornerShape(50), modifier = Modifier.heightIn(min = 54.dp)
                ) {
                    Icon(Icons.Outlined.Share, if (compact) "Share" else null, Modifier.size(20.dp))
                    if (!compact) {
                        Spacer(Modifier.width(8.dp))
                        Text("Share")
                    }
                }
                Button(
                    enabled = session.ready, onClick = save, shape = RoundedCornerShape(50),
                    modifier = Modifier.weight(1f).heightIn(min = 54.dp)
                ) {
                    Text(if (session.writing) "Preparing…" else "Save copy", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            if (session.loading || session.writing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (wide) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(
                        Modifier.width(previewWidth).fillMaxHeight().verticalScroll(rememberScrollState())
                            .padding(start = 20.dp, top = 8.dp, bottom = 20.dp)
                    ) { FitPreview(session, sidePanel = true) }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(scroll).padding(vertical = 8.dp)) {
                        Box(Modifier.padding(horizontal = 20.dp)) { FitControls(session) }
                        if (inline) actions()
                    }
                }
            } else {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 20.dp, top = 6.dp, end = 20.dp, bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        FitPreview(session, sidePanel = false)
                        HorizontalDivider(color = colors.outlineVariant)
                        FitControls(session)
                    }
                    if (inline) actions()
                }
            }
            if (!inline) {
                HorizontalDivider(color = colors.outlineVariant)
                actions()
            }
        }
    }
}
