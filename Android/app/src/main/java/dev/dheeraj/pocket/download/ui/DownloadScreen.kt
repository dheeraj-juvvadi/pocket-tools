package dev.dheeraj.pocket.download.ui

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.download.engine.DownloadEngine
import dev.dheeraj.pocket.ui.PocketArt
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Retain work across rotation, but never keep a shared link after leaving the picker. */
internal class PickerModel : ViewModel() {
    private var visit: String? = null
    private var picker by mutableStateOf<PickerSession?>(null)

    fun session(id: String) = picker?.takeIf { visit == id }

    fun open(id: String, source: PickerSource, link: String?, audio: Boolean, preferredHeight: Int) {
        if (visit == id) return
        picker?.close()
        visit = id
        picker = PickerSession(viewModelScope, source, link, audio, preferredHeight)
    }

    fun close(id: String) {
        if (visit != id) return
        picker?.close()
        picker = null
        visit = null
    }
}

@Composable
fun DownloadScreen(
    initialLink: String?, initialAudio: Boolean, onBack: () -> Unit, onQueued: () -> Unit,
    preferredHeight: Int = 1080,
) {
    val engine = rememberEngine()
    val id = rememberSaveable(initialLink, initialAudio, preferredHeight) { UUID.randomUUID().toString() }
    val app = LocalContext.current.applicationContext
    val activity = LocalActivity.current
    val model: PickerModel = viewModel()
    if (engine != null) {
        DisposableEffect(id, engine) {
            model.open(id, AndroidPickerSource(engine, app), initialLink, initialAudio, preferredHeight)
            onDispose {
                if (activity?.isChangingConfigurations != true) model.close(id)
            }
        }
    }
    val session = model.session(id)
    if (engine == null || session == null) {
        MediaPage { MediaHeader(if (initialAudio) "Save audio" else "Save media", onBack) }
        return
    }
    key(id) {
        val request = rememberTransferRequest(
            engine, onReady = { if (it == id) session.enqueue() }, onDenied = session::storageDenied
        )
        val scope = rememberCoroutineScope()
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            if (session.collection != null) scope.launch { session.refreshSpace() }
        }
        LaunchedEffect(session.queued) { if (session.queued) onQueued() }
        PickerContent(session, onBack, onSave = { request(id) })
    }
}

@Composable
internal fun PickerContent(session: PickerSession, onBack: () -> Unit, onSave: () -> Unit) {
    var beforeSelection by rememberSaveable { mutableStateOf<IntArray?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    fun back() {
        val previous = beforeSelection
        when {
            editing -> {
                session.cancelEdit()
                editing = false
            }
            previous != null -> {
                session.select(previous.toSet())
                beforeSelection = null
            }
            else -> onBack()
        }
    }
    BackHandler { back() }
    MediaPage {
        when {
            session.reading -> {
                MediaHeader(if (session.initialAudio) "Save audio" else "Save media", ::back)
                ReadingLink(session::changeLink)
            }
            session.collection == null || editing -> {
                MediaHeader(if (session.initialAudio) "Save audio" else "Save media", ::back)
                LinkForm(session, onSubmit = { value ->
                    editing = false
                    beforeSelection = null
                    session.inspect(value)
                })
            }
            beforeSelection != null -> SourceList(
                session, ::back, onApply = { beforeSelection = null }, onEdit = { editing = true }
            )
            else -> MediaDetails(
                session = session, back = ::back, onSave = onSave,
                onSource = {
                    if (session.rows.size > 1) beforeSelection = session.selected.toIntArray()
                    else editing = true
                }
            )
        }
    }
}

@Composable
private fun LinkForm(session: PickerSession, onSubmit: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var pasteError by remember { mutableStateOf<String?>(null) }
    fun submit(value: String) {
        if (value.isBlank()) return
        focus.clearFocus()
        onSubmit(value)
    }
    fun paste() {
        // Read text only after a deliberate tap. coerceToText can open arbitrary content URIs.
        scope.launch {
            val link = withContext(Dispatchers.IO) {
                try {
                    val clip = app.getSystemService(ClipboardManager::class.java)?.primaryClip
                    clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.take(65_536)?.toString()
                        ?.let(DownloadEngine::findLink)
                } catch (_: SecurityException) {
                    null
                }
            }
            if (link == null) pasteError = "Copy a public web link first." else submit(link)
        }
    }
    var focused by remember { mutableStateOf(false) }
    val problem = session.linkError
    val message = pasteError ?: problem?.message
    val typed = session.text.isNotBlank()
    val label = "Video or audio link"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tall = maxHeight > 380.dp
        val leading = (maxHeight * .095f).coerceAtMost(84.dp)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (tall) {
                Spacer(Modifier.height(leading))
                PocketArt(if (session.initialAudio) "audio" else "video", Modifier.size(132.dp))
                Spacer(Modifier.height(24.dp))
            }
            val shape = RoundedCornerShape(21.dp)
            val edge = when {
                message != null -> colors.error
                focused -> colors.primary
                else -> colors.onSurface.copy(alpha = .055f)
            }
            BasicTextField(
                value = session.text, onValueChange = { pasteError = null; session.edit(it.take(65_536)) },
                singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = label }
                    .background(colors.surfaceContainer, shape).border(if (focused) 1.5.dp else 1.dp, edge, shape),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false
                ),
                keyboardActions = KeyboardActions(onGo = { submit(session.text) }),
                decorationBox = { input ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 14.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PocketArt("link", Modifier.size(34.dp))
                        Box(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp)) {
                            if (session.text.isEmpty()) {
                                Text(
                                    label, Modifier.clearAndSetSemantics {},
                                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge
                                )
                            }
                            input()
                        }
                        if (session.text.isNotEmpty()) {
                            IconButton(onClick = { session.edit(""); pasteError = null }) {
                                Icon(Icons.Outlined.Close, "Clear link", Modifier.size(20.dp))
                            }
                        }
                    }
                }
            )
            if (message != null) MediaError(message, Modifier.fillMaxWidth().padding(top = 12.dp, start = 4.dp))
            Spacer(Modifier.height(20.dp))
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!typed || problem?.canRetry == false) {
                    MediaAction("Paste link", Icons.Outlined.ContentPaste, ::paste)
                } else {
                    if (problem != null) {
                        MediaAction("Try again", Icons.Outlined.Refresh, { submit(session.text) })
                    } else {
                        MediaAction("Check link", Icons.AutoMirrored.Outlined.ArrowForward, { submit(session.text) })
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = ::paste) { Text("Paste") }
                }
            }
            if (!typed && message == null) {
                Text(
                    "Or share a public link to Pocket.",
                    Modifier.padding(horizontal = 20.dp, vertical = 20.dp), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ReadingLink(cancel: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tall = maxHeight > 360.dp
        val leading = (maxHeight * .095f).coerceAtMost(84.dp)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (tall) {
                Spacer(Modifier.height(leading))
                PocketArt("link", Modifier.size(120.dp))
                Spacer(Modifier.height(24.dp))
            }
            Text(
                "Reading link…", Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(20.dp))
            LinearProgressIndicator(Modifier.width(168.dp).height(3.dp))
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = cancel) { Text("Cancel") }
        }
    }
}
