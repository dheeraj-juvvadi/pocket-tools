package dev.dheeraj.pocket.scan

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.dheeraj.pocket.ui.Header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun LiveCamera(actions: CameraActions, onFailure: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val haptic = LocalHapticFeedback.current
    val currentActions by rememberUpdatedState(actions)
    val failure by rememberUpdatedState(onFailure)
    val display = LocalView.current.display
    var degrees by remember(display) { mutableIntStateOf((display?.rotation ?: 0) * 90) }
    DisposableEffect(display) {
        // A 180° turn need not recreate the Activity.
        val manager = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (display != null && id == display.displayId) degrees = display.rotation * 90
            }
        }
        manager?.registerDisplayListener(listener, null)
        onDispose { manager?.unregisterDisplayListener(listener) }
    }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var previewView by remember { mutableStateOf<TextureView?>(null) }
    var finder by remember { mutableStateOf<Viewfinder?>(null) }
    var camera by remember { mutableStateOf<ScanCamera?>(null) }
    var light by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf(PageGuide()) }
    fun snap() {
        val current = camera ?: return
        if (capturing || finder == null) return
        capturing = true
        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
        current.capture()
    }
    fun track(next: PageGuide) {
        if (capturing) return
        guide = next
        if (next.capture) snap()
    }
    LifecycleResumeEffect(texture, degrees) {
        val stream = texture?.let { surface ->
            ScanCamera(context, degrees, onReady = { finder = it }, onFailure = { failure(it) },
                onPhoto = if (actions.pairing) null else { bytes -> currentActions.onPhoto?.invoke(bytes) },
                onCode = if (!actions.pairing) null else { code -> currentActions.onCode?.invoke(code) },
                onGuide = if (actions.automatic) ::track else null
            ).also { it.open(surface) }
        }
        camera = stream
        onPauseOrDispose {
            stream?.close()
            camera = null
            finder = null
            light = false
            capturing = false
            guide = PageGuide()
        }
    }
    if (actions.automatic && !capturing && finder?.automatic == false) {
        previewView?.let { LegacyPageGuide(it, checkNotNull(finder).aspect, ::track) }
    }
    LaunchedEffect(texture) {
        if (texture == null) {
            delay(8_000)
            failure("Couldn’t display the camera preview. Try again.")
        }
    }

    val preview: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier, contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(finder?.aspect ?: .75f).clip(RoundedCornerShape(20.dp))
                .background(Color.Black), contentAlignment = Alignment.Center) {
                CameraTexture(degrees) { buffer, view ->
                    texture = buffer
                    previewView = view
                }
                if (finder == null) {
                    CircularProgressIndicator(Modifier.size(28.dp).semantics { contentDescription = "Opening camera" },
                        color = Color.White, strokeWidth = 2.dp)
                } else {
                    val outline = guide.outline
                    if (outline != null) PageOutline(outline)
                    else FramingGuide(actions.pairing)
                }
            }
        }
    }
    val controls: @Composable (Boolean) -> Unit = { vertical ->
        val canCapture = !capturing && finder != null
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (actions.pairing) {
                Text("Point the camera at the Sift QR code on your Mac.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 280.dp))
                CameraImports(actions, stacked = vertical)
            } else {
                if (actions.automatic) {
                    val hint = when {
                        capturing -> "Capturing page"
                        else -> guide.hint.label
                    }
                    Text(hint, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                val shutter: @Composable () -> Unit = {
                    ShutterButton(canCapture, capturing, ::snap)
                }
                if (vertical) {
                    shutter()
                    CameraImports(actions, stacked = true)
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton(actions.image, enabled = !capturing) { Icon(Icons.Outlined.PhotoLibrary, "Photos") }
                        shutter()
                        IconButton(actions.alternative, enabled = !capturing) { Icon(Icons.Outlined.FolderOpen, "Files") }
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Header(actions.title, actions.back) {
            if (finder?.hasFlash == true) {
                IconToggleButton(light, onCheckedChange = {
                    light = it
                    camera?.light(it)
                }, enabled = !capturing) {
                    Icon(if (light) Icons.Outlined.FlashOn else Icons.Outlined.FlashOff,
                        if (light) "Turn off flash" else "Turn on flash")
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            if (maxWidth > maxHeight && maxWidth >= 460.dp) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    preview(Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.width(172.dp).verticalScroll(rememberScrollState())) { controls(true) }
                }
            } else {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    preview(Modifier.weight(1f).fillMaxWidth())
                    Column(Modifier.widthIn(max = 400.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) { controls(false) }
                }
            }
        }
    }
}

@Composable
private fun CameraTexture(degrees: Int, onTexture: (SurfaceTexture?, TextureView?) -> Unit) {
    val displayRotation by rememberUpdatedState(degrees)
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                    alignPreview(displayRotation)
                    onTexture(surface, this@apply)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = alignPreview(displayRotation)
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    onTexture(null, null)
                    return true
                }
            }
        }
    }, update = { it.alignPreview(degrees) })
}

/** Two-stream cameras still support auto capture. TextureView already applies orientation
 * and mirroring. Read one small preview at a time, leaving all analysis off the UI thread. */
@Composable
private fun LegacyPageGuide(view: TextureView, aspect: Float, onGuide: (PageGuide) -> Unit) {
    val update by rememberUpdatedState(onGuide)
    LaunchedEffect(view, aspect) {
        val width = minOf(320, (320 * aspect).roundToInt())
        val height = minOf(320, (320 / aspect).roundToInt())
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        val bytes = ByteArray(pixels.size)
        val tracker = PageTracker(0, false)
        try {
            while (isActive) {
                delay(230)
                val frame: Bitmap?=if (view.isAvailable) view.getBitmap(bitmap) else null
                if (frame == null) {
                    update(PageGuide(PageHint.Manual))
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val result = withContext(Dispatchers.Default) {
                    frame.getPixels(pixels, 0, width, 0, 0, width, height)
                    for (i in pixels.indices) bytes[i] = luma(pixels[i]).toByte()
                    tracker.read(bytes, width, height, width, now)
                }
                update(result)
                if (result.capture) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            update(PageGuide(PageHint.Manual))
        } finally {
            bitmap.recycle()
        }
    }
}

/** TextureView already accounts for sensor orientation. Undo the display rotation in
 * normalized coordinates so the complete buffer fits its upright aspect without stretching. */
private fun TextureView.alignPreview(degrees: Int) {
    if (width == 0 || height == 0) return
    val w = width.toFloat()
    val h = height.toFloat()
    setTransform(Matrix().apply {
        if (degrees % 180 != 0) setScale(h / w, w / h, w / 2, h / 2)
        postRotate(-degrees.toFloat(), w / 2, h / 2)
    })
}

@Composable
private fun ShutterButton(enabled: Boolean, capturing: Boolean, capture: () -> Unit) {
    val color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled || capturing) 1f else .45f)
    Box(Modifier.size(76.dp).clip(CircleShape).border(2.dp, color, CircleShape)
        .semantics { contentDescription = if (capturing) "Capturing page" else "Capture page" }
        .scanTap(enabled, capture), contentAlignment = Alignment.Center) {
        if (capturing) CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 2.dp)
        else Box(Modifier.size(62.dp).background(color, CircleShape))
    }
}

@Composable
private fun PageOutline(crop: Crop) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxSize()) {
        val corners = crop.points.map { Offset(it.x * size.width, it.y * size.height) }
        val path = Path().apply {
            moveTo(corners.first().x, corners.first().y)
            for (p in corners.drop(1)) lineTo(p.x, p.y)
            close()
        }
        drawPath(path, accent.copy(alpha = .10f))
        drawPath(path, Color.Black.copy(alpha = .35f), style = Stroke(4.dp.toPx()))
        drawPath(path, accent, style = Stroke(2.dp.toPx()))
        for (p in corners) {
            drawCircle(Color.White, 5.dp.toPx(), p)
            drawCircle(accent, 3.dp.toPx(), p)
        }
    }
}

@Composable
private fun FramingGuide(pairing: Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val edge = size.minDimension
        val inset = edge * .075f
        val width = if (pairing) edge * .76f else size.width - 2 * inset
        val height = if (pairing) width else size.height - 2 * inset
        val radius = minOf(10.dp.toPx(), edge * .04f)
        val length = radius * 2.4f
        val path = Path()
        for (x in listOf(-1f, 1f)) for (y in listOf(-1f, 1f)) {
            val left = center.x + x * width / 2
            val top = center.y + y * height / 2
            path.moveTo(left - x * length, top)
            path.lineTo(left - x * radius, top)
            path.quadraticTo(left, top, left, top - y * radius)
            path.lineTo(left, top - y * length)
        }
        drawPath(path, Color.Black.copy(alpha = .38f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
        drawPath(path, Color.White, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    }
}
