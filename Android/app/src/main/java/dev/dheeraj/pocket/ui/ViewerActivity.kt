package dev.dheeraj.pocket.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.dheeraj.pocket.Look
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.download.engine.MediaTypes
import dev.dheeraj.pocket.inferMime
import dev.dheeraj.pocket.sync.PocketVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PHOTOS = "dev.dheeraj.pocket.PHOTOS"
private const val BINARY = "application/octet-stream"

// A provider may only know that this is a file, or only supply a family such as video/*.
internal fun viewerMime(type: String?, name: String): String {
    val supplied = type.orEmpty().substringBefore(';').trim().lowercase()
    if (supplied.isNotEmpty() && supplied != BINARY && !supplied.endsWith("/*")) return when (supplied) {
        "application/mp4" -> "video/mp4"
        "application/x-pdf" -> "application/pdf"
        "application/ogg" -> "audio/ogg"
        else -> supplied
    }
    val extension = name.substringAfterLast('.', "").lowercase()
    val guessed = inferMime(name).takeUnless { it == BINARY }
        ?: MediaTypes.mimeOf(extension).takeUnless { it == BINARY }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    if (supplied.isBlank() || supplied == BINARY || supplied == "*/*") return guessed ?: BINARY
    return guessed?.takeIf { it.startsWith(supplied.dropLast(1)) } ?: supplied
}

internal val PocketFile.isPicture get() = mime.startsWith("image/") && mime != "image/svg+xml"
internal val PocketFile.playable get() = mime.startsWith("video/") || mime.startsWith("audio/")
internal val PocketFile.openLabel get() = if (playable) "Play" else "Open"
internal val PocketFile.openIcon get() = if (playable) Icons.Outlined.PlayArrow else Icons.Outlined.Visibility

internal fun PocketFile.withViewerMime(): PocketFile {
    val type = viewerMime(mime, name)
    return if (type == mime) this else copy(mime = type)
}

/** Pass only URI order. Keep a window around the tap if provider IDs would overflow a Binder transaction. */
private fun List<PocketFile>.photoOrder(uri: Uri): Array<String>? {
    val order = filter { it.isPicture && it.uri.scheme == "content" }.map { it.uri.toString() }.distinct()
    val selected = order.indexOf(uri.toString())
    if (selected < 0) return null
    var count = minOf(order.size, 256)
    while (count > 1) {
        val start = (selected - count / 2).coerceIn(0, order.size - count)
        val nearby = order.subList(start, start + count)
        if (nearby.sumOf { it.length } <= 65_536) return nearby.toTypedArray()
        count /= 2
    }
    return null
}

/** Keep the URI and type accessible to the download queue's Trim action. No implicit viewer intent. */
internal fun Context.viewerIntent(file: PocketFile, photos: List<PocketFile> = emptyList()): Intent {
    val mime = viewerMime(file.mime, file.name)
    return Intent(this, ViewerActivity::class.java).apply {
        setDataAndType(file.uri, mime)
        putExtra(Intent.EXTRA_TITLE, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (mime.startsWith("image/") && photos.size > 1) {
            photos.photoOrder(file.uri)?.let { putExtra(PHOTOS, it) }
        }
    }
}

fun Context.openFile(file: PocketFile, share: Boolean = false, photos: List<PocketFile> = emptyList()) {
    if (share) sendFile(file, share = true)
    else try {
        val target = viewerIntent(file, photos)
        if (this === applicationContext) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(target)
    } catch (_: Exception) {
        Toast.makeText(this, "Pocket couldn’t open this file.", Toast.LENGTH_SHORT).show()
    }
}

/** Only the explicit Share and Open in another app buttons leave Pocket. */
private fun Context.sendFile(file: PocketFile, share: Boolean) {
    try {
        val mime = viewerMime(file.mime, file.name)
        val intent = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, file.uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, mime)
        intent.clipData = ClipData.newRawUri(file.name, file.uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val target = if (share) Intent.createChooser(intent, "Share " + file.name) else intent
        if (this === applicationContext) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(target)
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(this, if (share) "Sharing isn’t available." else "No app can open this file.", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(this, "This file may have moved or access may have expired.", Toast.LENGTH_SHORT).show()
    }
}

/** Private, full-screen destination for both in-app taps and completed download notifications. */
class ViewerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null || uri.scheme != "content") {
            finish()
            return
        }
        val name = intent.getStringExtra(Intent.EXTRA_TITLE)?.ifBlank { null } ?: "File"
        val source = PocketFile(uri, name, viewerMime(intent.type, name), 0L)
        val photos = intent.getStringArrayExtra(PHOTOS).orEmpty().map(Uri::parse)
        val prefs = getSharedPreferences("pocket", MODE_PRIVATE)
        val look = Look.entries.getOrNull(prefs.getInt("look", Look.System.ordinal)) ?: Look.System
        if (source.playable || source.isPicture) window.setBackgroundDrawableResource(android.R.color.black)
        enableEdgeToEdge()
        setContent {
            val dark = when (look) {
                Look.Dark -> true
                Look.Light -> false
                Look.System -> isSystemInDarkTheme()
            }
            val file by produceState<PocketFile?>(if (source.mime == BINARY) null else source, source) {
                if (value == null) value = withContext(Dispatchers.IO) { info(uri)?.file ?: source }
            }
            val current = file
            val media = current?.let { it.playable || it.isPicture } == true
            LaunchedEffect(dark, media) {
                val clear = android.graphics.Color.TRANSPARENT
                val style = if (dark || media) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, android.graphics.Color.BLACK)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                if (media) WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
            PocketTheme(dark) {
                TouchFeedback(prefs.getBoolean("haptics", true)) {
                    Surface(Modifier.fillMaxSize(), color = if (media) Color.Black else MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            when {
                                current == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                                current.playable -> Player(current, ::finish)
                                current.isPicture -> PhotoPages(current, photos, ::finish)
                                current.mime == "application/pdf" -> PdfPages(current, ::finish)
                                else -> UnsupportedFile(current, ::finish)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Player(file: PocketFile, close: () -> Unit) {
    var controls by remember { mutableStateOf(true) }
    val audio = file.mime.startsWith("audio/")
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (audio) Box(Modifier.fillMaxWidth().fillMaxHeight(.5f).padding(top = 64.dp, bottom = 80.dp),
            contentAlignment = Alignment.Center) {
            PocketArt("audio", Modifier.size(160.dp))
        }
        PocketVideo(file.uri, Modifier.fillMaxSize(), audioOnly = audio, onControls = { controls = it })
        ViewerBar(file, close, visible = controls || audio, overlay = true)
    }
}

@Composable
internal fun ViewerBar(file: PocketFile, close: () -> Unit, visible: Boolean = true, overlay: Boolean = false) {
    val context = LocalContext.current
    val ink = if (overlay) Color.White else MaterialTheme.colorScheme.onBackground
    AnimatedVisibility(visible, enter = fadeIn(tween(120)), exit = fadeOut(tween(160))) {
        Row(Modifier.fillMaxWidth().background(if (overlay) Color.Black.copy(alpha = .66f) else Color.Transparent)
            .padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.Outlined.Close, "Close viewer", tint = ink) }
            Text(file.name, Modifier.weight(1f).padding(horizontal = 8.dp), color = ink,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton({ context.openFile(file, share = true) }) { Icon(Icons.Outlined.Share, "Share", tint = ink) }
        }
    }
}

@Composable
private fun UnsupportedFile(file: PocketFile, close: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        ViewerBar(file, close)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            PocketArt(file.artName(), Modifier.size(112.dp))
            Text("No preview for this file type", Modifier.padding(vertical = 16.dp),
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Button({ context.sendFile(file, share = false) }, Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Open in another app")
            }
        }
    }
}
