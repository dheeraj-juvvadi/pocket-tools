package dev.dheeraj.pocket.download.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.download.engine.DownloadRecord
import dev.dheeraj.pocket.download.engine.DownloadState
import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.Quality
import dev.dheeraj.pocket.ui.PocketArt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class QueueAction { Open, Share, Trim, Cancel, Retry, Remove }

@Composable
fun QueueScreen(onBack: () -> Unit, onNew: () -> Unit, onEditVideo: (Uri) -> Unit) {
    val context = LocalContext.current
    val engine = rememberEngine()
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    if (engine == null) {
        MediaPage { MediaHeader("Downloads", onBack) }
        return
    }
    val records by engine.downloads.collectAsStateWithLifecycle()
    var loaded by remember(engine) { mutableStateOf(false) }
    LaunchedEffect(engine) {
        engine.awaitHistory()
        loaded = true
    }
    val retry = rememberTransferRequest(engine, onReady = { id ->
        scope.launch(Dispatchers.IO) { engine.retry(id) }
    }, onDenied = {
        scope.launch {
            if (messages.showSnackbar(EngineError.STORAGE_PERMISSION.message, "Settings") == SnackbarResult.ActionPerformed) {
                context.openStorageSettings()
            }
        }
    })
    fun act(record: DownloadRecord, action: QueueAction) {
        scope.launch {
            try {
                when (action) {
                    QueueAction.Retry -> retry(record.id)
                    QueueAction.Cancel -> withContext(Dispatchers.IO) { engine.cancel(record.id) }
                    QueueAction.Remove -> withContext(Dispatchers.IO) { engine.remove(record.id) }
                    QueueAction.Open, QueueAction.Share, QueueAction.Trim -> {
                        // Both lookups check that the saved file is still readable. shareIntent is already a chooser.
                        val intent = if (action == QueueAction.Share) engine.shareIntent(record.id)
                            else engine.openIntent(record.id)
                        when {
                            intent == null -> messages.showSnackbar("This file is no longer in Downloads.")
                            action != QueueAction.Trim -> context.startActivity(intent)
                            record.kind == Quality.Kind.VIDEO && intent.data != null -> onEditVideo(checkNotNull(intent.data))
                            else -> messages.showSnackbar("This file can’t be trimmed.")
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ActivityNotFoundException) {
                messages.showSnackbar("No app can open this file.")
            } catch (_: SecurityException) {
                messages.showSnackbar("Pocket can’t access this file any more.")
            } catch (_: Exception) {
                messages.showSnackbar("Couldn’t complete that action. Try again.")
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        QueueContent(
            if (loaded || records.isNotEmpty()) records else null, onBack, onNew, ::act,
            onClear = { scope.launch(Dispatchers.IO) { engine.clearFinished() } }
        )
        SnackbarHost(messages, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun QueueContent(
    records: List<DownloadRecord>?, back: () -> Unit, onNew: () -> Unit,
    onAction: (DownloadRecord, QueueAction) -> Unit, onClear: () -> Unit,
) {
    val (active, finished) = remember(records) { records.orEmpty().partition { it.state.isActive } }
    MediaPage {
        MediaHeader("Downloads", back) {
            if (!records.isNullOrEmpty()) {
                Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainer, CircleShape)) {
                    IconButton(onClick = onNew, modifier = Modifier.size(44.dp)) {
                        Icon(Icons.Outlined.Add, "New download", Modifier.size(21.dp))
                    }
                    if (finished.isNotEmpty()) ClearHistory(onClear)
                }
            }
        }
        when {
            records == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            records.isEmpty() -> EmptyQueue(onNew)
            else -> {
                val working = remember(active) {
                    active.sortedWith(compareBy({ it.state == DownloadState.QUEUED }, { it.createdAt }))
                }
                LazyColumn(Modifier.fillMaxSize()) {
                    if (working.isNotEmpty()) {
                        item("active") { QueueSection("In progress", working.size) }
                        items(working, key = { it.id }) { QueueRow(it, onAction) }
                    }
                    if (finished.isNotEmpty()) {
                        item("history") { QueueSection("History", finished.size) }
                        items(finished, key = { it.id }) { QueueRow(it, onAction) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClearHistory(clear: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Outlined.MoreVert, "Download options", Modifier.size(21.dp))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Clear history") }, onClick = {
                expanded = false
                confirm = true
            })
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Clear download history?") },
            text = { Text("Saved files stay in Downloads. Active transfers will continue.") },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = { confirm = false; clear() }) { Text("Clear history") } }
        )
    }
}

@Composable
private fun QueueSection(text: String, count: Int) {
    Row(
        Modifier.padding(start = 20.dp, top = 20.dp, bottom = 10.dp).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(text, style = MaterialTheme.typography.titleLarge, fontSize = 21.sp)
        Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun ColumnScope.EmptyQueue(onNew: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        val leading = (maxHeight * .14f).coerceAtMost(112.dp)
        val tall = maxHeight > 360.dp
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (tall) {
                Spacer(Modifier.height(leading))
                PocketArt("folder", Modifier.size(152.dp))
                Spacer(Modifier.height(16.dp))
            }
            Text("No downloads yet", style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(
                "Add a link to save a video or audio file in Downloads/Pocket.",
                Modifier.padding(horizontal = 24.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
            MediaAction("Add a link", Icons.Outlined.Link, onNew)
        }
    }
}
