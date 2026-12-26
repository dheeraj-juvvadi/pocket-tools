package dev.dheeraj.pocket.sync

import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import dev.dheeraj.pocket.fit.FitEngine
import dev.dheeraj.pocket.fit.FitInput
import dev.dheeraj.pocket.fit.FitLimit
import dev.dheeraj.pocket.fit.displayBytes
import dev.dheeraj.pocket.storage.SpaceFull
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoSaveSheet(
    tile: MediaTile, usePreview: suspend (MediaTile, PreviewData) -> Uri, data: PreviewData?, local: ImageBitmap?, mobile: Boolean,
    onDismiss: () -> Unit, onRequestOriginal: () -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val touch = LocalHapticFeedback.current
    val file = tile.item
    // A transfer or a higher tier can finish mid-drag. Keep this draft tied to one source.
    val original by rememberSaveable(file.id) { mutableStateOf(tile.saved ?: tile.local) }
    val remote = original == null
    var preview by remember(file.id) { mutableStateOf(data) }
    LaunchedEffect(data) { if (remote && preview == null) preview = data }
    var plan by rememberSaveable(file.id) { mutableStateOf(PhotoSavePlan()) }
    var input by remember { mutableStateOf<FitInput?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    var proof by remember { mutableStateOf<PhotoSaveProof?>(null) }
    var draft by remember { mutableStateOf<ImageBitmap?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var target by rememberSaveable { mutableStateOf<Uri?>(null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val busy = picking || target != null
    val current = proof?.takeIf { it.plan == plan }
    var mime by remember(original) { mutableStateOf(
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "application/octet-stream") }
    val name = if (plan.edited) file.name.substringBeforeLast('.').take(80) +
        (if (remote) "-preview.jpg" else "-copy.jpg") else file.name
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(if (plan.edited) "image/jpeg" else mime)
    ) { destination ->
        picking = false
        target = destination
    }
    LaunchedEffect(original, if (remote) preview else null) {
        if (original == null && preview == null) return@LaunchedEffect
        try {
            original?.let { uri ->
                withContext(Dispatchers.IO) {
                    runCatching { app.contentResolver.getType(uri) }.getOrNull()
                }?.let { mime = it }
            }
            input = withContext(Dispatchers.IO) {
                val source = original ?: usePreview(tile, requireNotNull(preview))
                FitEngine.open(app.contentResolver, source)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { unavailable = true }
    }
    val range = remember(input) { input?.let { PhotoSaveRange(it.photo.size, it.originalBytes) } }

    // This bounded proof follows the finger while the full-size encoder is debounced.
    // Only the verified final encoding is ever counted or handed to the document picker.
    LaunchedEffect(input) {
        val source = input ?: return@LaunchedEffect
        snapshotFlow { plan }.collect { request ->
            draft = if (!request.edited) null else withContext(Dispatchers.Default) {
                try { photoSaveDraft(source, request).asImageBitmap() }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
        }
    }
    LaunchedEffect(input) {
        val source = input ?: return@LaunchedEffect
        snapshotFlow { plan }.collectLatest { request ->
            if (!request.edited) return@collectLatest
            delay(180)
            var result: PhotoSaveProof? = null
            try {
                withContext(Dispatchers.IO) { result = preparePhotoCopy(app, source, request) }
                proof = result
                awaitCancellation()
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: FitLimit) { failure = error.message }
            catch (_: SpaceFull) { failure = "Free some space or try a smaller copy." }
            catch (_: Exception) { failure = "Couldn’t make this copy. Try smaller dimensions." }
            finally {
                proof = null
                withContext(NonCancellable + Dispatchers.IO) { result?.release(app.cacheDir) }
            }
        }
    }
    val blocked = plan.edited && (unavailable || failure != null && current == null)
    LaunchedEffect(target, current, blocked) {
        val destination = target ?: return@LaunchedEffect
        if (plan.edited && current == null) {
            if (blocked) target = null
            return@LaunchedEffect
        }
        try {
            withContext(Dispatchers.IO) {
                if (plan.edited) {
                    requireNotNull(current).deliver(app, requireNotNull(input).photo.uri, destination, name)
                } else {
                    savePhotoOriginal(app.contentResolver, requireNotNull(original), destination, name,
                        input?.originalBytes ?: file.size.takeIf { it > 0L })
                }
            }
            touch.performHapticFeedback(HapticFeedbackType.Confirm)
            Toast.makeText(app, if (plan.edited) "Copy saved" else "Original saved", Toast.LENGTH_SHORT).show()
            onDismiss()
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: FitLimit) { failure = error.message }
        catch (_: Exception) { failure = "Couldn’t save here. Try another folder." }
        finally { target = null }
    }

    val colours = MaterialTheme.colorScheme
    val source = input
    val verified = remember(current) { current?.preview?.asImageBitmap() }
    val displayed = if (plan.edited) verified ?: draft else null
    val sourceImage = remember(source) { source?.photo?.preview?.asImageBitmap() }
    val picture = displayed ?: (if (remote) preview?.image else local) ?: sourceImage
    val summary = when {
        current != null -> (if (remote) "JPEG from preview" else "JPEG") + "  ·  " +
            current.size.label + " px  ·  " + displayBytes(current.bytes)
        plan.edited && failure != null -> if (remote) "JPEG from preview" else "JPEG copy"
        plan.edited -> if (remote) "Preparing JPEG from preview…" else "Preparing JPEG…"
        remote -> listOfNotNull("Preview", source?.photo?.size?.let { it.label + " px" },
            preview?.bytes?.size?.toLong()?.let(::displayBytes)).joinToString("  ·  ")
        else -> listOfNotNull(file.extension.uppercase().takeIf { it.isNotBlank() },
            source?.photo?.size?.let { it.label + " px" },
            (source?.originalBytes ?: file.size.takeIf { it > 0 })?.let(::displayBytes)).joinToString("  ·  ")
    }
    val queued = remote && (tile.wanted > 0 || tile.saved != null)
    fun update(next: PhotoSavePlan) {
        if (!busy && next != plan) {
            failure = null
            plan = next
        }
    }
    val locked by rememberUpdatedState(busy)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !locked })
    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() }, sheetState = sheet,
        containerColor = Color.Transparent, scrimColor = Color.Black, shape = androidx.compose.ui.graphics.RectangleShape,
        dragHandle = null, contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        // The sheet owns a separate window. The photo stage is dark in both themes,
        // while the navigation bar still follows the colour of the controls.
        val sheetView = LocalView.current
        SideEffect {
            val window = (sheetView.parent as? DialogWindowProvider)?.window
            if (window != null) WindowCompat.getInsetsController(window, sheetView).isAppearanceLightStatusBars = false
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xff09090a))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
            val height = maxHeight
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
                    if (picture != null) ZoomPhoto(picture, if (plan.edited) "Copy preview" else "Photo preview", {}, {})
                    else Text("Preview unavailable", color = Color.LightGray, style = MaterialTheme.typography.bodyMedium)
                }
                Surface(Modifier.fillMaxWidth().heightIn(max = height * .78f),
                    color = colours.background, shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)) {
                    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp)) {
                        Box(Modifier.padding(top = 10.dp, bottom = 4.dp).size(32.dp, 4.dp).align(Alignment.CenterHorizontally)
                            .background(colours.outlineVariant, RoundedCornerShape(50)))
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Save photo", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                                TextButton({
                                    touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                    update(PhotoSavePlan())
                                }, enabled = plan.edited && !busy) { Text("Reset") }
                            }
                            Text(summary, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.labelMedium, color = colours.onSurfaceVariant)
                            if (remote) {
                                val cost = file.size.takeIf { it > 0L }?.let { " · " + displayBytes(it) }.orEmpty()
                                Text(when {
                                    plan.edited -> "This copy uses the preview on your phone."
                                    queued -> if (tile.saved != null) "Original saved" else "Original requested"
                                    else -> "Original on Mac$cost. Keep your Mac online. " +
                                        if (mobile) "Mobile data charges may apply." else "Transfers over Wi-Fi."
                                }, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall,
                                    color = colours.onSurfaceVariant)
                            }
                            Spacer(Modifier.height(12.dp))
                            if (range != null) {
                                PhotoSaveSliders(range, plan, current, !busy, ::update)
                            } else if (unavailable || (remote && preview == null)) {
                                Text("Only the original is available.", style = MaterialTheme.typography.bodyMedium)
                            } else {
                                Box(Modifier.fillMaxWidth().height(204.dp), contentAlignment = Alignment.Center) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                            }
                            failure?.let { Text(it, Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodyMedium, color = colours.error) }
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onDismiss, enabled = !busy, colors = ButtonDefaults.textButtonColors(contentColor = colours.onSurface)) {
                                Text("Cancel")
                            }
                            Button(onClick = {
                                if (remote && !plan.edited) onRequestOriginal()
                                else {
                                    picking = true
                                    try { picker.launch(name) }
                                    catch (_: Exception) {
                                        picking = false
                                        failure = "Couldn’t open the file picker."
                                    }
                                }
                            }, enabled = !busy && (if (plan.edited) current != null else !queued),
                                modifier = Modifier.heightIn(min = 50.dp), contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp)) {
                                Text(if (target != null) "Saving…" else plan.action, textAlign = TextAlign.Center)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoSaveSliders(
    range: PhotoSaveRange, plan: PhotoSavePlan, proof: PhotoSaveProof?, enabled: Boolean, change: (PhotoSavePlan) -> Unit,
) {
    val fitting = plan.limitKB != null
    val quality = when {
        fitting -> proof?.quality
        plan.edited -> plan.quality ?: 94
        else -> null
    }
    val dimensions = when {
        fitting -> proof?.size
        plan.edited -> plan.export().size(range.source)
        else -> range.source
    }
    val automatic = if (fitting) "Auto · " else ""
    SaveSlider("Quality", quality?.let { "$automatic$it%" } ?: if (fitting) "Auto" else "Unchanged",
        quality ?: 101, 20, 101, enabled, plan.quality != null || fitting) { change(plan.withQuality(it)) }
    if (range.maximum.longest > range.minimumEdge) {
        SaveSlider("Dimensions", dimensions?.let { automatic + it.label + " px" } ?: "Auto",
            dimensions?.longest ?: range.maximum.longest, range.minimumEdge, range.maximum.longest, enabled,
            plan.edge != null || fitting) { change(plan.withEdge(it, range.maximum.longest)) }
    }
    val limits = range.limits
    val value = plan.limitKB?.let { kb -> limits.indexOfFirst { it >= kb }.coerceAtLeast(0) } ?: limits.size
    SaveSlider("Size limit", plan.limitKB?.let { "Under $it KB" } ?: "Off", value, 0, limits.size, enabled, fitting) {
        change(plan.copy(limitKB = limits.getOrNull(it)))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SaveSlider(
    label: String, description: String, value: Int, minimum: Int, maximum: Int,
    enabled: Boolean, changed: Boolean, update: (Int) -> Unit,
) {
    val colours = MaterialTheme.colorScheme
    val touch = LocalHapticFeedback.current
    val ink = if (changed) colours.primary else colours.onSurface
    val position = value.coerceIn(minimum, maximum)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(description, Modifier.weight(1.55f), style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.End, color = if (changed) ink else colours.onSurfaceVariant)
    }
    Slider(
        value = position.toFloat(), valueRange = minimum.toFloat()..maximum.toFloat(), enabled = enabled,
        onValueChange = { raw ->
            val next = raw.roundToInt().coerceIn(minimum, maximum)
            if (next != position) {
                if (next == maximum || next == minimum) touch.performHapticFeedback(HapticFeedbackType.SegmentTick)
                update(next)
            }
        },
        modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
            contentDescription = label
            stateDescription = description
        },
        thumb = {
            Canvas(Modifier.size(24.dp, 36.dp)) {
                drawCircle(colours.background, 11.dp.toPx())
                drawCircle(ink, 8.dp.toPx())
                drawCircle(colours.background, 3.dp.toPx())
            }
        },
        track = {
            Canvas(Modifier.fillMaxWidth().height(16.dp)) {
                val fraction = (position - minimum).toFloat() / (maximum - minimum)
                val start = Offset(0f, center.y)
                drawLine(colours.outlineVariant, start, Offset(size.width, center.y), 3.dp.toPx(), StrokeCap.Round)
                drawLine(ink.copy(alpha = if (changed) 1f else .45f), start,
                    Offset(size.width * fraction, center.y), 3.dp.toPx(), StrokeCap.Round)
                for (i in 1..9) {
                    drawCircle(colours.background, 1.dp.toPx(), Offset(size.width * i / 10f, center.y))
                }
            }
        },
    )
}
