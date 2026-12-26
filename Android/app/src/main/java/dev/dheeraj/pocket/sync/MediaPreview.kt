package dev.dheeraj.pocket.sync

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dheeraj.pocket.download.ui.formatBytes
import dev.dheeraj.pocket.PocketFile
import dev.dheeraj.pocket.ui.openFile
import kotlinx.coroutines.*

internal fun decodePreview(bytes: ByteArray,edge: Int): ImageBitmap? {
    val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
    if (edge <= 0 || opts.outWidth !in 1..4096 || opts.outHeight !in 1..4096) return null
    val longest = maxOf(opts.outWidth, opts.outHeight)
    opts.inSampleSize = 1
    while (longest / opts.inSampleSize / 2 >= edge) opts.inSampleSize *= 2
    opts.inJustDecodeBounds = false
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
    val decoded = maxOf(bitmap.width, bitmap.height)
    val output = if (decoded <= edge) bitmap else android.graphics.Bitmap.createScaledBitmap(
        bitmap, (bitmap.width * edge / decoded).coerceAtLeast(1),
        (bitmap.height * edge / decoded).coerceAtLeast(1), true)
    if (bitmap !== output) bitmap.recycle()
    output.prepareToDraw()
    return output.asImageBitmap()
}

internal class PreviewData(val bytes: ByteArray,val image: ImageBitmap?,val slot: String,val less: Boolean=false) {
    val clip get()=image==null
    val ext get()=if (clip) "mp4" else if (bytes[0].toInt()==82) "webp" else "jpg"
    val mime get()=if (clip) "video/mp4" else if (ext=="webp") "image/webp" else "image/jpeg"
}

/** Read only a display-sized rendition. ImageDecoder applies EXIF orientation
 * before rendering. Older devices reuse Pocket's bounded, oriented decoder. */
private suspend fun localPicture(context: Context, uri: Uri): ImageBitmap? = try {
    if (Build.VERSION.SDK_INT < 28) {
        val source = dev.dheeraj.pocket.photo.PhotoFiles.open(context.contentResolver, uri)
        if (source.draft !== source.preview) source.draft.recycle()
        source.preview.asImageBitmap()
    } else {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val size = info.size
            val edge = maxOf(size.width, size.height)
            if (edge > 2560) decoder.setTargetSize(
                (size.width * 2560L / edge).toInt().coerceAtLeast(1),
                (size.height * 2560L / edge).toInt().coerceAtLeast(1))
        }.apply { prepareToDraw() }.asImageBitmap()
    }
} catch (cancel: CancellationException) { throw cancel }
catch (_: Exception) { null }

private val Stage=Color(0xff09090a)

/** Opens a Pocket tool on a file already on this phone. Without a provider the
 * viewer falls back to its open callback, which lists every matching tool. */
internal val LocalPhotoTool = staticCompositionLocalOf<((String,Uri)->Unit)?> { null }

/** The open viewer and the slice of the library around it. Only one bounded
 * slice is held, however far the person swipes. */
internal class OpenPhotos(tiles: List<MediaTile>,first: Int,count: Int,start: Int,val library: Boolean,
                          private val load: (suspend (Int)->PhotoWindow)?=null) {
    private var tiles by mutableStateOf(tiles)
    private var first by mutableIntStateOf(first)
    private var total by mutableIntStateOf(count)
    /** Photos added or removed while the viewer is open move the catalog, not the open page. */
    private var shift by mutableIntStateOf(0)
    private val origin=start
    var page=start
    val pages get()=(total-shift).coerceAtLeast(1)
    val position get()=(page+shift).coerceAtLeast(0)
    val moved get()=page!=origin
    fun tile(page: Int)=tiles.getOrNull(page+shift-first)
    fun window() = PhotoWindow(MediaShelf(items = tiles, count = total), first)

    suspend fun around(page: Int) = around(page, refresh = false)

    suspend fun around(page: Int, refresh: Boolean) {
        val source=load ?: return
        val at=page+shift
        val end=first+tiles.size
        if (!refresh && at in first until end && (first==0 || at-first>=EDGE) && (end>=total || end-at>EDGE)) return
        val current=tile(page)?.item?.id
        val radius = PHOTO_PAGE * 3 / 2
        var next = source(maxOf(0, at - radius))
        if (next.shelf.items.isEmpty() && next.shelf.count == 0) return
        var found = next.shelf.items.indexOfFirst { it.item.id == current }
        if (current != null && found < 0 && next.shelf.count != total) {
            // A large incoming batch may have pushed this item beyond the
            // overlapping window. Try the count delta once, never scan the album.
            next = source(maxOf(0, at + next.shelf.count - total - radius))
            found = next.shelf.items.indexOfFirst { it.item.id == current }
        }
        if (next.shelf.items.isEmpty() || (current != null && found < 0)) return
        currentCoroutineContext().ensureActive()
        // One snapshot, so no frame pairs the new slice with the old position.
        Snapshot.withMutableSnapshot {
            if (found>=0) shift=next.first+found-page
            tiles=next.shelf.items
            first=next.first
            total=next.shelf.count
        }
    }
    private companion object { const val EDGE=24 }
}

/** Keeps the open photo, collection and Claude's picks through a rotation. */
internal class PhotoSession : ViewModel() {
    var viewer by mutableStateOf<OpenPhotos?>(null)
    var story by mutableStateOf<PhotoStory?>(null)
    var answer by mutableStateOf<List<MediaTile>?>(null)
    fun clear() { viewer=null; story=null; answer=null }
}

@Composable
internal fun PhotoViewer(photos: OpenPhotos,sync: SiftSync,close: ()->Unit,open: (Uri)->Unit,
                         pictureModifier: Modifier = Modifier) {
    val cache = LocalGalleryThumbnails.current
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        val first = remember(photos) { photos.tile(photos.page) }
        val cached = remember(photos, cache) { first?.let { cache?.get(it.thumbnailKey()) } }
        var controls by remember(photos) { mutableStateOf(false) }
        // The tapped photo already has pixels. Draw it before creating a pager,
        // formatters, the save sheet's launchers and the playback controls.
        if (!controls && cached != null && first != null) {
            Image(cached, first.item.name, pictureModifier.fillMaxSize().background(Stage), contentScale=ContentScale.Fit)
            LaunchedEffect(photos) { withFrameNanos { }; controls = true }
        } else ViewerPages(photos,sync,close,open,pictureModifier)
    }
}

@Composable
private fun ViewerPages(photos: OpenPhotos, sync: SiftSync, close: () -> Unit, open: (Uri) -> Unit,
                        pictureModifier: Modifier) {
    val pager = rememberPagerState(photos.page) { photos.pages }
    val page = pager.settledPage
    val original = photos.tile(page)
    val state by sync.state.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(photos) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val settled = resumed && !pager.isScrollInProgress
    var pageError by remember(page) { mutableStateOf(false) }
    var pageRetry by remember { mutableIntStateOf(0) }
    SideEffect { photos.page = page }
    val available = if (original?.local != null) state.media.local else state.media.mac
    var previousCount by remember(photos) { mutableIntStateOf(available) }
    LaunchedEffect(page, pageRetry, available) {
        pageError = false
        try {
            photos.around(page, refresh = previousCount != available)
            previousCount = available
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { pageError = true }
        if (photos.tile(page) == null) pageError = true
    }

    // Keep one live record. A completed transfer replaces the preview in place,
    // even when many items have the same filename.
    var fresh by remember(original?.item?.id) { mutableStateOf<MediaTile?>(null) }
    LaunchedEffect(original?.item?.id, state.mediaRevision, settled) {
        if (!settled || original == null || original.local != null) return@LaunchedEffect
        try {
            fresh = sync.galleryTile(original.item.id)
            if (fresh==null && state.withdrawals>0 && state.mediaLink) close()
        }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Continue to display the known item. */ }
    }
    val tile = fresh ?: original
    val id = tile?.item?.id
    val uri = tile?.saved ?: tile?.local
    val movie = tile?.item?.kind == "video"
    val online = LocalGalleryOnline.current
    var zoomed by remember(id) { mutableStateOf(false) }
    var chrome by remember(id) { mutableStateOf(true) }
    var usingActions by remember(id) { mutableStateOf(false) }
    var media by remember(id, tile?.item?.album, tile?.item?.detail) { mutableStateOf<PreviewData?>(null) }
    var local by remember(id, uri) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(id) { mutableStateOf(false) }
    var problem by remember(id) { mutableStateOf<String?>(null) }
    var retry by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, uri, tile?.item?.detail, tile?.item?.album, tile?.item?.image != null, tile?.preview, settled, online, retry) {
        if (tile == null || !settled) return@LaunchedEffect
        problem = null
        if (uri != null) {
            if (!movie && local == null) {
                loading = true
                try {
                    local = withContext(Dispatchers.IO) { localPicture(context, uri) }
                    if (local == null) problem = "Couldn’t open this photo"
                } finally { loading = false }
            }
            if (movie || local != null) media = null
            return@LaunchedEffect
        }
        if (movie && tile.item.detail == null) return@LaunchedEffect
        if (tile.item.album == null && tile.item.image == null) return@LaunchedEffect
        loading = true
        try {
            val complete = deliverPhoto(movie, tile.item.detail != null, online, media,
                load = { high -> sync.preview(tile, highQuality = high) }, display = { media = it })
            if (!complete) problem = when {
                movie && tile.item.detail == null -> "Full video on your Mac"
                !online && !state.mobile -> if (movie) "Clip needs Wi-Fi" else "Higher quality needs Wi-Fi"
                !online -> "Offline"
                movie -> "Clip unavailable"
                media != null -> "Higher quality unavailable"
                else -> "Preview unavailable"
            }
        } finally { loading = false }
    }

    val view = LocalView.current
    DisposableEffect(view, chrome) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            val bars = WindowCompat.getInsetsController(window, view)
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (chrome) bars.show(WindowInsetsCompat.Type.systemBars()) else bars.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
    val density = LocalDensity.current
    var bottom by remember { mutableIntStateOf(0) }
    val pull = remember { DismissPhoto() }
    val scope = rememberCoroutineScope()
    val canPull by rememberUpdatedState(!zoomed && !pager.isScrollInProgress)
    val dismiss by rememberUpdatedState(close)
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - pull.progress * .85f }.background(Stage)) {
        HorizontalPager(pager, Modifier.fillMaxSize().galleryMotion(pager.isScrollInProgress)
            .clipToBounds().pointerInput(pull) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!canPull) return@awaitEachGesture
                val velocity = VelocityTracker()
                velocity.addPosition(down.uptimeMillis, down.position)
                var tracking = false
                val origin = pull.distance
                pull.animation?.cancel()
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size != 1 || !canPull) break
                    val finger = event.changes.first()
                    val delta = finger.position - down.position
                    velocity.addPosition(finger.uptimeMillis, finger.position)
                    if (!tracking && delta.getDistance() > viewConfiguration.touchSlop) {
                        if (delta.y <= abs(delta.x) || finger.isConsumed) break
                        tracking = true
                    }
                    if (tracking) {
                        finger.consume()
                        pull.move(origin + delta.y - viewConfiguration.touchSlop, size.height)
                    }
                } while (finger.pressed)
                if (tracking || pull.distance > 0f) {
                    val speed = velocity.calculateVelocity().y
                    val leave = pull.progress > .23f || (speed > 950.dp.toPx() && pull.distance > viewConfiguration.touchSlop)
                    pull.release(scope, size.height, speed, leave) { dismiss() }
                }
            }
        }.graphicsLayer {
            translationY = pull.distance
            scaleX = 1f - .16f * pull.progress
            scaleY = scaleX
        }, userScrollEnabled = !zoomed,
            pageSpacing = 12.dp) { index ->
            val current = index == page
            val item = if (current) tile else photos.tile(index)
            if (item == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (current && pageError) TextButton({ pageRetry++ }) { Text("Retry", color = Color.White) }
                    else CircularProgressIndicator(Modifier.size(26.dp), color = Color.White, strokeWidth = 2.dp)
                }
            } else key(item.item.id) {
                val thumb = rememberGalleryThumb(item, sync, 460, immediate = current)
                val picture = if (current) local ?: media?.image ?: thumb.image else thumb.image
                val play = current && movie && (uri != null || media?.clip == true)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (picture != null && current && !movie) {
                        ZoomPhoto(picture, item.item.name, { chrome = !chrome }, { zoomed = it }, pictureModifier)
                    } else if (picture != null) {
                        Image(picture, item.item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    } else if (!play && (!thumb.missing || (current && loading))) {
                        CircularProgressIndicator(Modifier.size(26.dp), color = Color.White, strokeWidth = 2.dp)
                    } else if (!play && current) {
                        Text(if (movie) "Video preview unavailable" else "Photo preview unavailable",
                            style = MaterialTheme.typography.bodyMedium, color = Color.LightGray)
                    }
                    if (play) {
                        GalleryVideo(uri, if (uri == null) media?.bytes else null, settled && !usingActions,
                            with(density) { bottom.toDp() }) { chrome = it }
                    } else if (movie && current) {
                        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { chrome = !chrome } })
                    }
                }
            }
        }
        AnimatedVisibility(chrome, Modifier.align(Alignment.TopCenter), enter = fadeIn(tween(120)), exit = fadeOut(tween(140))) {
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(
                0f to Color.Black.copy(alpha = .84f), .69f to Color.Black.copy(alpha = .71f), 1f to Color.Transparent))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 4.dp, end = 16.dp, bottom = 38.dp).heightIn(min = 60.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.Outlined.Close, if (movie) "Close video" else "Close photo", tint = Color.White) }
                if (tile != null) {
                    Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                        Text(photoMoment(tile.item.date), color = Color.White, style = MaterialTheme.typography.titleSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tile.item.name, color = Color.LightGray, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                }
            }
        }
        if (tile != null) key(tile.item.id) {
            Box(Modifier.align(Alignment.BottomCenter)) {
                ViewerActions(tile, state, sync, media, local, loading, problem, { retry++ }, { problem = it },
                    close, open, chrome, { bottom = it }, { usingActions = it })
            }
        }
    }
}

private class DismissPhoto {
    var distance by mutableFloatStateOf(0f)
    var progress by mutableFloatStateOf(0f)
    var animation: Job? = null

    fun move(value: Float, height: Int) {
        distance = value.coerceAtLeast(0f)
        progress = (distance / height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    fun release(scope: CoroutineScope, height: Int, speed: Float, leave: Boolean, close: () -> Unit) {
        animation = scope.launch {
            animate(distance, if (leave) height.toFloat() else 0f, initialVelocity = speed,
                animationSpec = spring(dampingRatio = 1f, stiffness = if (leave) 620f else 850f)) { y, _ ->
                move(y, height)
            }
            if (leave) close()
        }
    }
}

@Composable
private fun RowScope.ViewerTool(title: String,icon: ImageVector,action: ()->Unit) {
    Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable(role=Role.Button,onClick=action)
        .heightIn(min=60.dp).padding(vertical=8.dp,horizontal=2.dp),horizontalAlignment=Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.Center) {
        Icon(icon,null,Modifier.size(23.dp),tint=Color.White)
        Spacer(Modifier.height(4.dp))
        Text(title,color=Color.White,style=MaterialTheme.typography.labelMedium,maxLines=2,
            textAlign=androidx.compose.ui.text.style.TextAlign.Center,overflow=TextOverflow.Ellipsis)
    }
}

/** Everything here works on the file itself, inside Pocket. Sharing uses Android's own sheet. */
@Composable
private fun LocalTools(tile: MediaTile,uri: Uri,close: ()->Unit,open: (Uri)->Unit,save: () -> Unit) {
    val context=LocalContext.current
    val tool=LocalPhotoTool.current
    val movie=tile.item.kind=="video"
    fun use(id: String) { close(); if (tool!=null) tool(id,uri) else open(uri) }
    Row(Modifier.fillMaxWidth()) {
        if (movie) {
            if (tool!=null) ViewerTool("Trim",Icons.Outlined.ContentCut) { use("video-trim") }
        } else {
            ViewerTool("Edit",Icons.Outlined.Tune) { use("photo") }
            if (tool!=null) ViewerTool("Fit to size",Icons.Outlined.PhotoSizeSelectLarge) { use("fit") }
        }
        ViewerTool("Share",Icons.Outlined.Share) {
            context.openFile(PocketFile(uri,tile.item.name,if (movie) "video/*" else "image/*",tile.item.date),share=true)
        }
        if (movie || tool!=null) ViewerTool("All tools",Icons.Outlined.GridView) { close(); open(uri) }
        if (!movie) ViewerTool("Save", Icons.Outlined.Download, save)
    }
}

@Composable
private fun ViewerActions(
    tile: MediaTile, state: SyncState, sync: SiftSync, data: PreviewData?, local: ImageBitmap?, loading: Boolean,
    problem: String?, retry: () -> Unit, report: (String?) -> Unit, close: () -> Unit, open: (Uri) -> Unit,
    visible: Boolean, measured: (Int) -> Unit, interacting: (Boolean) -> Unit,
) {
    val touch = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tool = LocalPhotoTool.current
    val file = tile.item
    val uri = tile.saved ?: tile.local
    val movie = file.kind == "video"
    var working by remember { mutableStateOf(false) }
    var savedTier by remember { mutableStateOf<Boolean?>(null) }
    val saved = data != null && savedTier == data.less
    var confirm by remember { mutableStateOf(false) }
    var savingPhoto by rememberSaveable(file.id) { mutableStateOf(false) }
    fun openSave() {
        if (working) return
        touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
        savingPhoto = true
    }
    var tools by remember { mutableStateOf(false) }
    var hadOriginal by remember { mutableStateOf(tile.saved != null) }
    LaunchedEffect(tile.saved) {
        if (tile.saved != null && !hadOriginal) touch.performHapticFeedback(HapticFeedbackType.Confirm)
        hadOriginal = tile.saved != null
    }
    fun run(preview: PreviewData?, action: suspend (PreviewData) -> Unit) {
        if (preview == null || working) return
        working = true
        report(null)
        scope.launch {
            try { action(preview) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { report("Couldn’t finish. Check available space.") }
            finally { working = false }
        }
    }
    fun save(preview: PreviewData?, destination: Uri?) = run(preview) {
        sync.savePreview(tile, it, destination)
        savedTier = it.less
        touch.performHapticFeedback(HapticFeedbackType.Confirm)
    }
    fun use(action: String?) {
        tools = false
        run(data) {
            val copy = sync.usePreview(tile, it)
            currentCoroutineContext().ensureActive()
            if (action == "share") {
                context.openFile(PocketFile(copy, file.name.substringBeforeLast('.') + "-preview." + it.ext, it.mime, file.date), share = true)
            } else {
                close()
                if (tool != null && action != null) tool(action, copy) else open(copy)
            }
        }
    }
    var pending by remember { mutableStateOf<PreviewData?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(data?.mime ?: "*/*")) {
        if (it != null) save(pending, it)
        pending = null
    }
    fun savePreview() {
        tools = false
        if (working || saved || data == null) return
        if (Build.VERSION.SDK_INT >= 29) save(data, null)
        else {
            pending = data
            picker.launch(file.name.substringBeforeLast('.').take(60) + "-preview." + data.ext)
        }
    }
    val occupied = tools || confirm || working || pending != null || savingPhoto
    LaunchedEffect(occupied) { interacting(occupied) }
    AnimatedVisibility(visible || occupied, enter = fadeIn(tween(120)), exit = fadeOut(tween(140))) {
        // Keep the transport above the actions, regardless of the decorative fade.
        val fade = with(LocalDensity.current) { 28.dp.roundToPx() }
        Column(Modifier.fillMaxWidth().onSizeChanged { measured((it.height - fade).coerceAtLeast(0)) }
            .background(Brush.verticalGradient(0f to Color.Transparent, .26f to Color.Black.copy(alpha = .72f),
                .7f to Color.Black.copy(alpha = .84f), 1f to Color.Black.copy(alpha = .93f)))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 12.dp).padding(top = 40.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val caption = when {
                working -> "Preparing preview…"
                problem != null -> problem
                uri != null -> (if (tile.saved != null) "Original saved" else "On this phone") +
                    if (file.size > 0) "  ·  " + formatBytes(file.size) else ""
                saved -> if (Build.VERSION.SDK_INT >= 29) "Saved to Downloads › Pocket" else "Preview saved"
                tile.wanted < 0 -> "Original unavailable"
                tile.wanted > 0 -> if (tile.offset > 0) formatBytes(tile.offset) + " received" else "Waiting for the original"
                data?.image != null -> (if (file.detail != null && !data.less) "HD" else "Preview") +
                    "  ·  " + data.image.width + " × " + data.image.height + "  ·  " + formatBytes(data.bytes.size.toLong())
                data?.clip == true -> "Silent preview  ·  full video on your Mac"
                loading -> if (movie) "Loading clip" else "Loading preview"
                movie -> "Full video on your Mac"
                else -> "Small preview"
            }
            Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 24.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Text(caption, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                    color = Color.LightGray, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (problem != null && !loading && (file.detail != null || !movie)) {
                    TextButton(retry, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) { Text("Retry") }
                }
            }
            if (uri != null) {
                Box(Modifier.widthIn(max = 640.dp)) { LocalTools(tile, uri, close, open, ::openSave) }
            } else {
                if (tile.wanted > 0 && tile.offset > 0 && file.size > 0) LinearProgressIndicator(
                    progress = { (tile.offset.toFloat() / file.size).coerceIn(0f, 1f) },
                    modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth())
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    if (data != null) {
                        ViewerTool("Share", Icons.Outlined.Share) { use("share") }
                        Box(Modifier.weight(1f)) {
                            Row(Modifier.fillMaxWidth()) {
                                ViewerTool("Tools", Icons.Outlined.GridView) { tools = true }
                            }
                            DropdownMenu(tools, { tools = false }) {
                                if (tool != null && movie) DropdownMenuItem(text = { Text("Trim preview clip") }, onClick = { use("video-trim") })
                                if (tool != null && !movie) {
                                    DropdownMenuItem(text = { Text("Edit preview") }, onClick = { use("photo") })
                                    DropdownMenuItem(text = { Text("Fit to size") }, onClick = { use("fit") })
                                }
                                if (!movie) DropdownMenuItem(text = { Text(if (saved) "Preview saved" else "Save preview") },
                                    enabled = !working && !saved, onClick = ::savePreview)
                                DropdownMenuItem(text = { Text("All tools") }, onClick = { use(null) })
                            }
                        }
                        if (movie) ViewerTool(if (saved) "Saved" else "Save copy",
                            if (saved) Icons.Outlined.Check else Icons.Outlined.Download, ::savePreview)
                    }
                    if (!movie) ViewerTool("Save", Icons.Outlined.Download, ::openSave)
                    if (tile.wanted > 0) ViewerTool("Cancel", Icons.Outlined.Close) { sync.saveOriginal(file.id, cancel = true) }
                    else if (movie) ViewerTool(when {
                        tile.wanted < 0 -> "Retry original"
                        data != null -> "Original"
                        else -> "Get full video"
                    }, Icons.Outlined.CloudDownload) { confirm = true }
                }
            }
        }
    }
    if (savingPhoto && !movie) PhotoSaveSheet(tile, sync::usePreview, data, local, state.mobile,
        onDismiss = { savingPhoto = false },
        onRequestOriginal = { savingPhoto = false; confirm = true })
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(if (movie) "Get the full video?" else "Save the original?") },
        text = { Text((if (file.size > 0) formatBytes(file.size) + " from your Mac. " else "The full file comes from your Mac. ") +
            (if (state.mobile) "Mobile data charges may apply. " else "The transfer waits for Wi-Fi. ") +
            "Keep your Mac online with Sift running.") },
        confirmButton = { TextButton({ confirm = false; sync.saveOriginal(file.id) }) { Text(if (movie) "Get video" else "Save original") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
}

@Composable
internal fun ZoomPhoto(image: ImageBitmap,name: String,tap: ()->Unit,zoomed: (Boolean)->Unit,modifier: Modifier = Modifier) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val shown by rememberUpdatedState(image)
    val scope = rememberCoroutineScope()
    var motion by remember { mutableStateOf<Job?>(null) }
    val notify by rememberUpdatedState(zoomed)
    val tapped by rememberUpdatedState(tap)
    fun transform(center: Offset, delta: Offset, change: Float) {
        if (size.width==0 || size.height==0) return
        val next=(zoom*change).coerceIn(1f,6f)
        val focus=center-Offset(size.width*.5f,size.height*.5f)
        val shifted=(pan-focus)*(next/zoom)+focus+delta
        val fit=minOf(size.width.toFloat()/shown.width,size.height.toFloat()/shown.height)
        val x=((shown.width*fit*next-size.width)/2).coerceAtLeast(0f)
        val y=((shown.height*fit*next-size.height)/2).coerceAtLeast(0f)
        pan=Offset(shifted.x.coerceIn(-x,x),shifted.y.coerceIn(-y,y))
        zoom=next
        notify(next>1.01f)
    }
    fun toggle(center: Offset) {
        motion?.cancel()
        val target = if (zoom > 1.01f) 1f else 2.75f
        motion = scope.launch {
            animate(zoom, target, animationSpec = spring(stiffness = 640f, dampingRatio = 1f)) { value, _ ->
                transform(center, Offset.Zero, value / zoom)
            }
        }
    }
    LaunchedEffect(size, image) {
        // A preview can have a slightly different aspect ratio. Re-clamp the
        // existing transform without resetting the user's point of interest.
        transform(Offset(size.width * .5f, size.height * .5f), Offset.Zero, 1f)
    }
    // The higher tier replaces the pixels in place, so zoom survives the change.
    Image(image,name,modifier.fillMaxSize().onSizeChanged { size=it }
        .semantics { customActions=listOf(CustomAccessibilityAction(if (zoom>1.01f) "Zoom out" else "Zoom in") {
            toggle(Offset(size.width*.5f,size.height*.5f)); true
        }) }
        .pointerInput(Unit) { detectTapGestures(onDoubleTap={ toggle(it) },onTap={ tapped() }) }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed=false, pass=PointerEventPass.Initial)
                motion?.cancel()
                var multi = false
                do {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } > 1) multi = true
                    // At rest, one finger belongs to the pager for the next photo.
                    if (zoom>1.01f || multi) {
                        val change=event.calculateZoom()
                        val delta=event.calculatePan()
                        val center=event.calculateCentroid(useCurrent=false)
                        if (center!=Offset.Unspecified && (change!=1f || delta!=Offset.Zero)) transform(center,delta,change)
                        event.changes.forEach { if (multi || it.positionChanged()) it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
        .graphicsLayer { scaleX=zoom;scaleY=zoom;translationX=pan.x;translationY=pan.y },contentScale=ContentScale.Fit)
}

/** Android's platform decoder reads a bounded authenticated buffer. There is
 * no new media dependency and no decrypted clip left on disk after playback. */
internal class ClipSource(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize()=bytes.size.toLong()
    override fun close()=Unit
    override fun readAt(position: Long,buffer: ByteArray,offset: Int,size: Int): Int {
        if (position<0L || position>=bytes.size) return -1
        val count=minOf(size,bytes.size-position.toInt())
        bytes.copyInto(buffer,offset,position.toInt(),position.toInt()+count)
        return count
    }
}
