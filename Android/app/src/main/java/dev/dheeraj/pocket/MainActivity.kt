package dev.dheeraj.pocket

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.animation.Crossfade
import dev.dheeraj.pocket.fit.FitScreen
import dev.dheeraj.pocket.download.engine.DownloadState
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dheeraj.pocket.download.engine.DownloadEngine
import dev.dheeraj.pocket.download.ui.DownloadScreen
import dev.dheeraj.pocket.download.ui.QueueScreen
import dev.dheeraj.pocket.extras.ExtraScreen
import dev.dheeraj.pocket.photo.PhotoScreen
import dev.dheeraj.pocket.scan.ScannerScreen
import dev.dheeraj.pocket.ui.*
import dev.dheeraj.pocket.video.VideoScreen
import java.io.Serializable
import java.util.UUID

private data class Destination(
    val tool: String,
    val link: String? = null,
    val sources: List<String> = emptyList(),
    val setup: UploadSetup? = null,
    val depth: Int = 0,
    val key: String = UUID.randomUUID().toString()
) : Serializable

class MainActivity : ComponentActivity() {
    private var incoming by mutableStateOf<Destination?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) incoming = receive(intent)
        setContent {
            val store: PocketStore = viewModel()
            val dark = when (store.look) {
                Look.Dark -> true
                Look.Light -> false
                Look.System -> isSystemInDarkTheme()
            }
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            PocketTheme(dark = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    TouchFeedback(store.haptics) {
                        LifecycleResumeEffect(store) {
                            dev.dheeraj.pocket.storage.PocketSpace.maintain(context = this@MainActivity)
                            store.sound.active = true
                            store.sync.permissionsChanged()
                            val visible = store.sync.visible()
                            onPauseOrDispose { visible.cancel(); store.sound.active = false }
                        }
                        if (incoming != null && !store.welcomed) LaunchedEffect(incoming) { store.finishWelcome() }
                        Crossfade(store.welcomed, animationSpec = tween(190, easing = QuickOut), label = "Open Pocket") { entered ->
                            if (entered) Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                                PocketContent(store, incoming) { incoming = null }
                            } else Welcome(store, store::finishWelcome)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)?.let { incoming = it }
    }

    private fun receive(intent: Intent?): Destination? {
        if (intent == null || intent.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return null
        val mime = intent.type.orEmpty()
        if (mime.startsWith("text/")) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(65_536)?.toString().orEmpty()
            val link = DownloadEngine.findLink(text)
            return if (link == null && text.isNotBlank()) Destination("qr-create", text.take(3000))
                else Destination("download", link)
        }
        val items = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        val sources = items.asSequence().filter { uri ->
            val authority = uri.authority?.substringAfterLast('@')
            uri.scheme == "content" && !authority.isNullOrBlank() && !authority.startsWith(packageName + ".")
        }
            .map { it.toString() }.filter { it.length <= 4096 }.take(100).toList()
        if (sources.isEmpty()) return null
        return when {
            mime.startsWith("image/") || mime.startsWith("video/") || mime == "application/pdf" ->
                Destination("desk", sources = sources.distinct())
            else -> null
        }
    }
}

@Composable
private fun PocketContent(store: PocketStore, incoming: Destination?, consumed: () -> Unit) {
    val context = LocalContext.current
    val engine = remember { DownloadEngine.get(context) }
    val records by engine.downloads.collectAsStateWithLifecycle()
    var stack by rememberSaveable { mutableStateOf(arrayListOf(Destination("home"))) }
    val top = stack.last()
    val touch = LocalHapticFeedback.current
    var previousActive by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(records) {
        if (records.any { it.id in previousActive && it.state == DownloadState.COMPLETED }) {
            touch.performHapticFeedback(HapticFeedbackType.Confirm)
            store.sound.finished("download")
        }
        previousActive = records.asSequence().filter { it.state.isActive }.map { it.id }.toSet()
    }
    val state = rememberSaveableStateHolder()
    var pending by remember { mutableStateOf<Destination?>(null) }

    fun push(route: Destination) {
        if (stack.last().tool == route.tool && route.sources.isEmpty() && route.link == null) return
        stack = ArrayList(stack + route.copy(depth = stack.size))
    }
    fun go(tool: String, uri: Uri? = null) = push(Destination(tool, sources = listOfNotNull(uri?.toString())))
    fun back() {
        if (stack.size <= 1) return
        val last = stack.last()
        stack = ArrayList(stack.dropLast(1))
        state.removeState(last.key)
    }
    fun replace(route: Destination) {
        stack.drop(1).forEach { state.removeState(it.key) }
        stack = arrayListOf(stack.first(),route.copy(depth = 1))
    }
    fun useFile(uri: Uri) {
        val next = Destination("desk", sources = listOf(uri.toString()))
        // Starting the next action from an export must not resurrect an old editing session.
        replace(next)
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { selected ->
        val sources = selected.filter { it.scheme == "content" }.map(Uri::toString).distinct()
        when {
            sources.size > 100 -> Toast.makeText(context, "Choose up to 100 files at once.", Toast.LENGTH_LONG).show()
            sources.isNotEmpty() -> {
                val desk = Destination("desk", sources = sources)
                if (top.tool == "desk") replace(desk) else push(desk)
            }
        }
    }
    val pick: () -> Unit = {
        runCatching { choose.launch(arrayOf("image/*","application/pdf","video/*")) }
            .onFailure { Toast.makeText(context, "No file picker is available.", Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(incoming?.key) {
        incoming?.let {
            if (top.tool in setOf("home","library","tools","queue","settings","desk","voices")) replace(it)
            else pending = it
            consumed()
        }
    }
    pending?.let { waiting ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text("Open shared item?") },
            text = { Text("This will close your current tool and discard any unsaved edits.") },
            confirmButton = { TextButton({ pending = null; replace(waiting) }) { Text("Open item") } },
            dismissButton = { TextButton({ pending = null }) { Text("Stay here") } })
    }
    BackHandler(stack.size > 1) { back() }
    AnimatedContent(top, modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            val dir = if (targetState.depth >= initialState.depth) 1 else -1
            (fadeIn(tween(155)) + slideInHorizontally(tween(200)) { dir * it / 12 }) togetherWith
                (fadeOut(tween(115)) + slideOutHorizontally(tween(155)) { -dir * it / 18 })
        }, label = "Tool") { page ->
        state.SaveableStateProvider(page.key) {
            val owner = rememberViewModelStoreOwner()
            val uris = remember(page) { page.sources.map(Uri::parse) }
            val returnToPrevious: () -> Unit = { if (stack.last().key == page.key) back() }
            val open: (String) -> Unit = { if (stack.last().key == page.key) go(it) }
            val save: (Uri, String) -> Unit = { uri, name ->
                store.addFile(uri, name)
                if (stack.last().key == page.key) {
                    touch.performHapticFeedback(HapticFeedbackType.Confirm)
                    store.sound.finished(page.tool)
                }
            }
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalNextAction provides ::useFile,
                dev.dheeraj.pocket.sync.LocalPhotoTool provides { tool, uri -> if (stack.last().key==page.key) go(tool,uri) }) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = 800.dp).fillMaxSize()) {
                        when (page.tool) {
                            "home" -> Home(store,records,open, paste = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.take(65_536)?.toString()
                                val link = text?.let(DownloadEngine::findLink)
                                if (link == null) Toast.makeText(context,"No link copied. Enter one here.",Toast.LENGTH_SHORT).show()
                                push(Destination("download", link))
                            }, choose = pick, onFile = { go("desk", it.uri) })
                            "voices" -> Voices(store.sound, returnToPrevious)
                            "sift" -> dev.dheeraj.pocket.sync.SiftScreen(store.sync,returnToPrevious,{ go("recall") },{ go("gallery") }) { go("desk",it) }
                            "gallery" -> dev.dheeraj.pocket.sync.MediaGallery(store.sync,returnToPrevious,
                                { if (stack.getOrNull(stack.lastIndex-1)?.tool == "sift") back() else go("sift") }) { go("desk",it) }
                            "recall" -> dev.dheeraj.pocket.sync.RecallScreen(store.sync,returnToPrevious,
                                { go("desk",it) },{ push(Destination("download",it)) },{ go("sift") })
                            "welcome" -> Welcome(store, returnToPrevious)
                            "desk" -> FileDesk(uris, returnToPrevious, pick, { operation, files ->
                                push(Destination(operation, sources = files.map(Uri::toString)))
                            }, { push(Destination("download", it)) })
                            "fit" -> if (uris.size > 1 || (uris.isNotEmpty() && page.setup?.large == true)) {
                                ExtraScreen(dev.dheeraj.pocket.extras.ExtraTools.PHOTO_COMPRESS,
                                    returnToPrevious, save, uris, setup = page.setup ?: UploadSetup(kb = 100))
                            } else FitScreen(uris.firstOrNull(), returnToPrevious, save, page.setup) { photos, settings ->
                                if (stack.last().key == page.key) {
                                    val target = Destination("fit", setup = settings, depth = page.depth,
                                        sources = photos.map(Uri::toString))
                                    stack = ArrayList(stack.dropLast(1) + target)
                                    state.removeState(page.key)
                                }
                            }
                            "tools" -> ToolsScreen(store, returnToPrevious) { match ->
                                if (stack.last().key == page.key) push(Destination(match.tool.id, setup = match.setup))
                            }
                            "settings" -> SettingsScreen(store, engine, returnToPrevious, open)
                            "library" -> Library(store, engine, records, returnToPrevious) { tool,uri -> go(tool,uri) }
                            "photo" -> PhotoScreen(returnToPrevious, save, uris.firstOrNull())
                            "scan" -> ScannerScreen(returnToPrevious, save, uris)
                            "download","audio" -> DownloadScreen(page.link, page.tool == "audio", returnToPrevious,
                                { replace(Destination("queue")) }, store.preferredHeight)
                            "queue" -> QueueScreen(returnToPrevious, { go("download") }, { uri -> go("desk",uri) })
                            "text","palette" -> ImageLab(page.tool == "text", uris.firstOrNull(), returnToPrevious, save)
                            "video-trim","video-mute","video-frame","video-audio" ->
                                VideoScreen(page.tool, returnToPrevious, save, uris.firstOrNull())
                            else -> ExtraScreen(page.tool, returnToPrevious, save, uris, page.link, page.setup)
                        }
                    }
                }
            }
        }
    }
}
