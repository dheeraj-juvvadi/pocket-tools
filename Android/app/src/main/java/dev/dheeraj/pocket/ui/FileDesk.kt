package dev.dheeraj.pocket.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.util.Size
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.*
import dev.dheeraj.pocket.intelligence.ScreenshotActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

internal data class FileInfo(val file: PocketFile, val bytes: Long?)
internal fun Context.info(uri: Uri): FileInfo? {
    if (uri.scheme != "content") return null
    val resolver = contentResolver
    val type = runCatching { resolver.getType(uri) }.getOrNull()
    var name: String? = null
    var size: Long? = null
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index != -1) name = it.getString(index)?.take(255)
                val offset = it.getColumnIndex(OpenableColumns.SIZE)
                if (offset != -1 && !it.isNull(offset)) size = it.getLong(offset).takeIf { n -> n >= 0 }
            }
        }
    }
    if (type == null && name == null) return null
    val title = name?.ifBlank { null } ?: "Shared file"
    val mime = type?.takeUnless { it.isBlank() || it == "application/octet-stream" } ?: inferMime(title)
    return FileInfo(PocketFile(uri, title, mime, 0L), size)
}

internal fun PocketFile.artName() = when {
    mime == "application/pdf" -> "pdf"
    mime.startsWith("image/") -> "photo"
    mime.startsWith("audio/") -> "audio"
    mime.startsWith("video/") -> "video"
    mime.startsWith("text/") -> "text"
    else -> "folder"
}

@Composable
internal fun FilePicture(file: PocketFile, modifier: Modifier = Modifier, crop: Boolean = true) {
    val context = LocalContext.current
    val key = file.uri.toString() + ":" + file.created + ":desk"
    val preview by produceState(thumbnailCache.get(key), key) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val bitmap = when {
                    file.mime == "application/pdf" -> resolver.openFileDescriptor(file.uri, "r")?.use { fd ->
                        PdfRenderer(fd).use { doc ->
                            if (doc.pageCount == 0) return@withContext null
                            doc.openPage(0).use { page ->
                                val scale = 384f / max(page.width, page.height).coerceAtLeast(1)
                                val w = (page.width * scale).toInt().coerceIn(1,384)
                                val h = (page.height * scale).toInt().coerceIn(1,384)
                                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                                    eraseColor(android.graphics.Color.WHITE)
                                    page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                        }
                    }
                    Build.VERSION.SDK_INT >= 29 && file.artName() in setOf("photo","video") ->
                        resolver.loadThumbnail(file.uri, Size(480, 480), null)
                    file.mime.startsWith("image/") -> {
                        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                        resolver.openInputStream(file.uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                        bounds.inJustDecodeBounds = false
                        while (max(bounds.outWidth,bounds.outHeight) / bounds.inSampleSize > 480) bounds.inSampleSize *= 2
                        resolver.openInputStream(file.uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                    }
                    else -> null
                }
                bitmap?.also { if (it.allocationByteCount <= 1_500_000) thumbnailCache.put(key,it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
        }
    }
    val image = preview
    Box(modifier, contentAlignment = Alignment.Center) {
        if (image == null) PocketArt(file.artName(), Modifier.fillMaxSize(.72f))
        else Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = if (crop) ContentScale.Crop else ContentScale.Fit)
        if (file.mime.startsWith("video/") && image != null) {
            Icon(Icons.Outlined.PlayArrow, null, tint = Color.White,
                modifier = Modifier.size(35.dp).background(Color.Black.copy(.55f), CircleShape).padding(6.dp))
        }
    }
}

/** The same exported URI can be passed to the next tool without going through a file picker. */
internal fun relatedTools(mimes: List<String>): List<String> {
    if (mimes.isEmpty()) return emptyList()
    if (mimes.all { it.startsWith("image/") && it != "image/svg+xml" }) {
        return if (mimes.size == 1) listOf("photo","fit","redact","scan","text","photo-clean","qr-read","palette","photo-compress","images-to-pdf")
        else listOf("fit","scan","stitch","images-to-pdf","photo-compress","photo-clean")
    }
    if (mimes.all { it == "application/pdf" }) return if (mimes.size > 1) listOf("pdf-merge") else
        listOf("pdf-sign","pdf-compress","pdf-organize","pdf-split","pdf-password","pdf-to-images","pdf-merge")
    return if (mimes.size == 1 && mimes.first().startsWith("video/"))
        listOf("video-trim","video-audio","video-frame","video-mute") else emptyList()
}

@Composable
internal fun FileFan(files: List<PocketFile>, modifier: Modifier, select: (PocketFile) -> Unit) {
    if (files.isEmpty()) return
    val opened = remember { Animatable(0f) }
    LaunchedEffect(Unit) { opened.animateTo(1f, tween(225, easing = QuickOut)) }
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val h = minOf(maxHeight * .72f, maxWidth * .51f)
        val offset = minOf(maxWidth * .215f, h * .56f)
        files.indices.reversed().forEach { k ->
            val file = files[k]
            val sign = if (k == 0) 0f else if (k == 1) -1f else 1f
            val shape = RoundedCornerShape(14.dp)
            FilePicture(file, Modifier.align(Alignment.TopCenter).padding(top = 12.dp).height(h).width(h*.78f)
                .graphicsLayer {
                    rotationZ = (if (sign == 0f) -2f else 13f*sign) * opened.value
                    translationX = offset.toPx() * sign * opened.value
                    translationY = if (k == 0) 2.dp.toPx() else -3.dp.toPx()
                }.shadow(if (k == 0) 6.dp else 3.dp, shape).clip(shape)
                .background(c.surfaceContainer).border(2.dp,c.surface,shape)
                .clickable(role = Role.Button) { select(file) }.semantics { contentDescription = "Use " + file.name })
        }
        Text(files.first().name, modifier = Modifier.align(Alignment.BottomCenter)
            .clickable { select(files.first()) }.padding(horizontal = 18.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun FileDesk(
    uris: List<Uri>, back: () -> Unit, pick: () -> Unit,
    open: (String, List<Uri>) -> Unit, link: (String) -> Unit
) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val t = MaterialTheme.typography
    var focus by rememberSaveable(uris) { mutableIntStateOf(0) }
    val info by produceState<List<FileInfo>?>(null, uris) {
        value = withContext(Dispatchers.IO) { uris.mapNotNull(context::info) }
    }
    val entries = info.orEmpty()
    val current = entries.getOrNull(focus) ?: entries.firstOrNull()
    val all = relatedTools(entries.map { it.file.mime })
    Column(Modifier.fillMaxSize()) {
        Header(if (uris.size == 1) "File actions" else uris.size.toString() + " files", back) {
            IconButton(pick) { Icon(Icons.Outlined.FolderOpen, "Choose other files") }
        }
        if (info == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else if (current == null) Column(Modifier.fillMaxSize().padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            PocketArt("folder", Modifier.size(120.dp))
            Text("File unavailable", style = t.headlineMedium)
            Text("It may have moved or access may have expired.", textAlign = TextAlign.Center, color = c.onSurfaceVariant)
            Button(pick, Modifier.padding(top = 18.dp).heightIn(min = 50.dp)) { Text("Choose another file") }
        } else Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            val file = current.file
            FilePicture(file, Modifier.fillMaxWidth().height(226.dp).clip(RoundedCornerShape(23.dp))
                .background(c.surfaceContainer).padding(6.dp), crop = false)
            if (entries.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 11.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    entries.forEachIndexed { n, item ->
                        val shape = RoundedCornerShape(12.dp)
                        FilePicture(item.file, Modifier.size(57.dp).clip(shape).background(c.surfaceContainer)
                            .border(2.dp, if (n == focus) c.primary else Color.Transparent, shape)
                            .clickable { focus = n }.semantics { selected = n == focus; contentDescription = item.file.name })
                    }
                }
            }
            Text(file.name, style = t.titleMedium, modifier = Modifier.fillMaxWidth().padding(top = 15.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(file.mime.substringAfter('/').takeUnless { it == "*" }?.uppercase() ?: file.type,
                current.bytes?.let { if (it < 10_000_000) dev.dheeraj.pocket.fit.displayBytes(it) else Formatter.formatShortFileSize(context, it) }).joinToString("   ·   "),
                color = c.onSurfaceVariant, style = t.bodyMedium, modifier = Modifier.padding(top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton({ context.openFile(file) }, Modifier.weight(1f).heightIn(min = 49.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp));Text("Open")
                }
                Button({ context.openFile(file, true) }, Modifier.weight(1f).heightIn(min = 49.dp)) {
                    Icon(Icons.Outlined.Share, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp));Text("Share")
                }
            }
            if (entries.size != uris.size) Text("Some files could not be opened. Only readable files are shown.",
                style = t.bodySmall, color = c.error)
            if (file.artName() == "photo" && file.mime != "image/svg+xml") {
                ScreenshotActions(file.uri, link, { open("text",listOf(file.uri)) }, Modifier.padding(bottom = 12.dp))
            }
            if (entries.size > 1 && all.isNotEmpty()) {
                ToolActions("Use all " + entries.size, all) { open(it, entries.map { item -> item.file.uri }) }
            }
            val single = relatedTools(listOf(file.mime))
            if (single.isNotEmpty()) ToolActions(if (entries.size > 1) "This file" else "Quick actions", single) {
                open(it, listOf(file.uri))
            }
        }
    }
}

@Composable
private fun ToolActions(title: String, ids: List<String>, open: (String) -> Unit) {
    val t = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    Text(title, style = t.headlineSmall, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
    ids.mapNotNull(ToolCatalog::find).forEach { tool ->
        Row(Modifier.fillMaxWidth().heightIn(min = 61.dp).clip(RoundedCornerShape(15.dp))
            .clickable(role = Role.Button) { open(tool.id) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(tool.icon, null, tint = c.onSurface, modifier = Modifier.size(23.dp))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(tool.title, style = t.titleSmall)
                Text(tool.summary, style = t.bodySmall, color = c.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(19.dp), tint = c.outline)
        }
    }
}
