package dev.dheeraj.pocket.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.sync.ZoomPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PhotoPages(file: PocketFile, photos: List<Uri>, close: () -> Unit) {
    val context = LocalContext.current
    val order = remember(photos, file.uri) { if (file.uri in photos) photos else listOf(file.uri) }
    val pager = rememberPagerState(initialPage = order.indexOf(file.uri)) { order.size }
    val uri = order[pager.settledPage]
    var controls by remember(uri) { mutableStateOf(true) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        PageStrip(pager, photo = true, tap = { controls = !controls }, modifier = Modifier.fillMaxSize()) { index, edge ->
            context.contentResolver.viewerPhoto(order[index], edge)
        }
        key(uri) {
            val selected by produceState(if (uri == file.uri) file else PocketFile(uri, "Photo", "image/*", 0L)) {
                if (uri != file.uri) withContext(Dispatchers.IO) { context.info(uri)?.let { value = it.file } }
            }
            ViewerBar(selected, close, visible = controls, overlay = true)
        }
        if (controls && order.size > 1) {
            PageControls(pager, photo = true, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp))
        }
    }
}

@Composable
internal fun PdfPages(file: PocketFile, close: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var document by remember { mutableStateOf<PdfRenderer?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(file.uri, attempt) {
        failed = false
        try {
            withContext(Dispatchers.IO) {
                checkNotNull(resolver.openFileDescriptor(file.uri, "r")).use { descriptor ->
                    val pdf = PdfRenderer(descriptor)
                    try {
                        check(pdf.pageCount > 0)
                        document = pdf
                        awaitCancellation()
                    } finally {
                        synchronized(pdf) { pdf.close() }
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } catch (_: OutOfMemoryError) {
            failed = true
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ViewerBar(file, close)
        val pdf = document
        when {
            failed -> PageError("This PDF may be locked, damaged or unavailable.", photo = false) { attempt++ }
            pdf == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { PageLoading(false) }
            else -> {
                val count = remember(pdf) { pdf.pageCount }
                val pager = rememberPagerState { count }
                PageStrip(pager, photo = false, tap = {}, modifier = Modifier.weight(1f).fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer).padding(12.dp)) { index, edge ->
                    pdf.viewerPage(index, edge)
                }
                PageControls(pager, photo = false, modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}

// One screen-sized decode for the settled page. Neighbours are cheap while following a swipe.
private val pageWorkers = Dispatchers.IO.limitedParallelism(2)

@Composable
private fun PageStrip(
    pager: PagerState, photo: Boolean, tap: () -> Unit, modifier: Modifier,
    read: (index: Int, edge: Int) -> Bitmap
) {
    var zoomed by remember(pager.settledPage) { mutableStateOf(false) }
    HorizontalPager(pager, modifier.clipToBounds(), pageSpacing = 12.dp, userScrollEnabled = !zoomed) { index ->
        val current = pager.settledPage == index
        var attempt by remember { mutableIntStateOf(0) }
        var failed by remember { mutableStateOf(false) }
        val image by produceState<ImageBitmap?>(null, current, attempt) {
            failed = false
            try {
                value = withContext(pageWorkers) {
                    read(index, if (current) 2048 else 448).apply { prepareToDraw() }.asImageBitmap()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } catch (_: OutOfMemoryError) {
                failed = true
            }
        }
        Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
            val bitmap = image
            val label = (if (photo) "Photo " else "Page ") + (index + 1) + " of " + pager.pageCount
            when {
                bitmap == null && failed -> PageError(if (photo) "Couldn’t open this photo." else "Couldn’t draw this page.",
                    photo) { attempt++ }
                bitmap == null -> PageLoading(photo)
                current -> ZoomPhoto(bitmap, label, tap, { zoomed = it })
                else -> Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }
}

@Composable
private fun PageControls(pager: PagerState, photo: Boolean, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val current = pager.settledPage
    val kind = if (photo) "photo" else "page"
    val ink = if (photo) Color.White else MaterialTheme.colorScheme.onBackground
    val plate = if (photo) Color.Black.copy(alpha = .68f) else Color.Transparent
    val buttons = IconButtonDefaults.iconButtonColors(contentColor = ink, disabledContentColor = ink.copy(alpha = .38f))
    fun move(delta: Int) {
        if (!pager.isScrollInProgress) scope.launch { pager.animateScrollToPage(current + delta) }
    }
    Row(modifier.background(plate, CircleShape), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ move(-1) }, enabled = current > 0, colors = buttons) {
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Previous " + kind)
        }
        val position = (current + 1).toString() + " of " + pager.pageCount
        Text(if (photo) position else "Page " + position,
            Modifier.padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelMedium, color = ink)
        IconButton({ move(1) }, enabled = current + 1 < pager.pageCount, colors = buttons) {
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Next " + kind)
        }
    }
}

@Composable
private fun PageLoading(photo: Boolean) {
    CircularProgressIndicator(Modifier.size(28.dp), color = if (photo) Color.White else MaterialTheme.colorScheme.primary,
        strokeWidth = 2.dp)
}

@Composable
private fun PageError(message: String, photo: Boolean, retry: () -> Unit) {
    val ink = if (photo) Color.White else MaterialTheme.colorScheme.onBackground
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(message, color = ink, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        TextButton(retry, colors = ButtonDefaults.textButtonColors(contentColor = ink)) { Text("Try again") }
    }
}
