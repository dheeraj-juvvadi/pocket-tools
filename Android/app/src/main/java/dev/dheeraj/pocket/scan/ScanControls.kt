package dev.dheeraj.pocket.scan

import android.animation.ValueAnimator
import android.graphics.Bitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.Header
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.ToolButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val ScanEase = CubicBezierEasing(.23f, 1f, .32f, 1f)

/** Use only for a new surface or a newly loaded preview, never for live corner motion. */
@Composable
internal fun Modifier.scanEntrance(delayMs: Int = 0, tilt: Float = 0f): Modifier {
    if (!ValueAnimator.areAnimatorsEnabled()) return this
    val arrival = remember { Animatable(0f) }
    LaunchedEffect(arrival) { arrival.animateTo(1f, tween(220, delayMs, ScanEase)) }
    return graphicsLayer {
        val left = 1f - arrival.value
        alpha = arrival.value
        scaleX = 1f - .045f * left
        scaleY = scaleX
        translationY = 10.dp.toPx() * left
        rotationZ = tilt * left
    }
}

@Composable
internal fun Modifier.scanTap(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed && enabled) .97f else 1f,
        tween(130, easing = ScanEase), label = "Press"
    )
    return graphicsLayer { scaleX = scale; scaleY = scale }
        .clickable(interaction, LocalIndication.current, enabled, role = Role.Button, onClick = onClick)
}

@Composable
internal fun ScanButton(
    label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier,
    primary: Boolean = false, enabled: Boolean = true
) {
    if (primary && enabled) {
        ToolButton(label, icon, onClick, modifier)
        return
    }
    val colors = MaterialTheme.colorScheme
    val ink = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .4f)
    Row(
        modifier.clip(CircleShape).background(colors.surfaceContainerHigh).scanTap(enabled, onClick)
            .heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(9.dp))
        Text(label, color = ink, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun PaperPreview(bitmap: Bitmap, modifier: Modifier = Modifier, small: Boolean = false) {
    val shape = RoundedCornerShape(if (small) 3.dp else 7.dp)
    Image(
        bitmap.asImageBitmap(), contentDescription = null,
        modifier = modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height)
            .shadow(if (small) 2.dp else 5.dp, shape)
            .background(Color.White, shape)
            .border(1.dp, Color.Black.copy(alpha = .065f), shape).clip(shape),
        contentScale = ContentScale.Fit
    )
}

@Composable
internal fun PageImage(
    store: ScanStorage, page: ScanPage, edge: Int, modifier: Modifier = Modifier,
    content: @Composable BoxScope.(Bitmap) -> Unit = { bitmap ->
        PaperPreview(bitmap, small = edge <= 300)
    }
) {
    var preview by remember(store, page.key, edge) { mutableStateOf<Bitmap?>(null) }
    var retry by remember(page, edge) { mutableIntStateOf(0) }
    var failed by remember(page, edge, retry) { mutableStateOf(false) }
    var waiting by remember(page, edge, retry) { mutableStateOf(false) }
    LaunchedEffect(store, page, edge, retry) {
        // Retain the last successful edit while a new rotation or filter is rendering.
        val hint = launch { delay(150); waiting = true }
        try {
            preview = store.render(page, edge)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } catch (_: OutOfMemoryError) {
            failed = true
        } finally {
            hint.cancel()
            waiting = false
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val bitmap = preview
        when {
            failed && edge > 300 -> Column(
                Modifier.widthIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Outlined.BrokenImage, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text("Page unavailable", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Text(
                    "Try again or replace this page.", textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
                )
                TextButton(onClick = { retry++ }) { Text("Retry") }
            }
            failed -> Icon(Icons.Outlined.BrokenImage, "Page unavailable", tint = MaterialTheme.colorScheme.error)
            bitmap != null -> content(bitmap)
            waiting && edge > 300 -> CircularProgressIndicator(
                Modifier.size(26.dp).semantics { contentDescription = "Loading page" }, strokeWidth = 2.dp
            )
        }
    }
}

/** The first page stays in front. A one-page file never pretends to have a stack behind it. */
@Composable
internal fun PageStack(store: ScanStorage, pages: List<ScanPage>, modifier: Modifier = Modifier) {
    val count = minOf(3, pages.size)
    val motion = ValueAnimator.areAnimatorsEnabled()
    val fan = remember { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(Unit) { if (motion) fan.animateTo(1f, tween(250, easing = ScanEase)) }
    Box(modifier, contentAlignment = Alignment.Center) {
        for (index in count - 1 downTo 0) {
            val side = when {
                count == 1 -> 0f
                count == 2 -> if (index == 0) .4f else -.65f
                index == 1 -> 1f
                index == 2 -> -1f
                else -> 0f
            }
            val page = pages[index]
            key(page.key) {
                PageImage(
                    store, page, 240,
                    Modifier.fillMaxSize(.78f).graphicsLayer {
                        val spread = fan.value
                        rotationZ = side * 13f * spread
                        translationX = size.width * .27f * side * spread
                        translationY = if (index == 0) 0f else -size.height * .055f * spread
                        scaleX = 1f - .04f * index
                        scaleY = scaleX
                    }
                )
            }
        }
    }
}

internal class CaptureActions(
    val auto: () -> Unit, val camera: () -> Unit, val gallery: () -> Unit, val files: () -> Unit
)

@Composable
internal fun CaptureButtons(actions: CaptureActions, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ToolButton("Auto scan", Icons.Outlined.DocumentScanner, actions.auto, Modifier.fillMaxWidth())
        Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(24.dp))
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SourceChoice("Camera", Icons.Outlined.CameraAlt, actions.camera, Modifier.weight(1f))
            SourceChoice("Photos", Icons.Outlined.PhotoLibrary, actions.gallery, Modifier.weight(1f))
            SourceChoice("Files", Icons.Outlined.FolderOpen, actions.files, Modifier.weight(1f))
        }
    }
}

@Composable
private fun SourceChoice(title: String, icon: ImageVector, action: () -> Unit, modifier: Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(20.dp)).scanTap(onClick = action).heightIn(min = 68.dp)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)
    ) {
        Icon(icon, null, Modifier.size(22.dp))
        Text(title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun EmptyScanner(
    actions: CaptureActions, wide: Boolean, back: () -> Unit, canUndo: Boolean, undo: () -> Unit
) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Header("PDF scanner", back) {
            if (canUndo) IconButton(onClick = undo) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo") }
        }
        if (wide) {
            var armed by remember { mutableStateOf(false) }
            Row(
                Modifier.weight(1f).widthIn(max = 980.dp).fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                SwipeScanner(actions.auto, Modifier.weight(1f).fillMaxHeight(), caption = false) { armed = it }
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    ScanCaption(armed)
                    Spacer(Modifier.height(24.dp))
                    CaptureButtons(actions)
                }
            }
        } else {
            Column(
                Modifier.weight(1f).widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                SwipeScanner(actions.auto, Modifier.weight(1f).fillMaxWidth(), caption = true)
                CaptureButtons(
                    actions, Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(top = 18.dp, bottom = 20.dp).scanEntrance(delayMs = 50)
                )
            }
        }
    }
}

@Composable
private fun ScanCaption(armed: Boolean) {
    val largeText = LocalDensity.current.fontScale > 1.4f
    Text(
        if (armed) "Release to scan" else "Swipe up to scan",
        style = if (largeText) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge,
        textAlign = TextAlign.Center,
        color = if (armed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground
    )
    Spacer(Modifier.height(8.dp))
    Text(
        if (largeText) "Up to $MAX_SCAN_PAGES pages per PDF." else "Straighten and combine up to $MAX_SCAN_PAGES pages in one PDF.",
        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(max = 290.dp)
    )
}

/** Drag the artwork itself. The gesture is also available as a tap and a labelled button. */
@Composable
private fun SwipeScanner(start: () -> Unit, modifier: Modifier, caption: Boolean, notify: (Boolean) -> Unit = {}) {
    val currentAction by rememberUpdatedState(start)
    val scope = rememberCoroutineScope()
    val feedback = LocalHapticFeedback.current
    val threshold = with(LocalDensity.current) { 58.dp.toPx() }
    var y by remember { mutableFloatStateOf(0f) }
    var recovery by remember { mutableStateOf<Job?>(null) }
    val armed by remember(threshold) { derivedStateOf { y <= -threshold } }
    val motion = ValueAnimator.areAnimatorsEnabled()
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { notify(armed) }
    fun settle(speed: Float) {
        recovery?.cancel()
        if (!motion) {
            y = 0f
            return
        }
        recovery = scope.launch {
            animate(
                initialValue = y, targetValue = 0f, initialVelocity = speed.coerceIn(-700f, 700f),
                animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMedium)
            ) { value, _ -> y = value }
        }
    }
    Column(
        modifier.padding(vertical = 8.dp).scanEntrance(tilt = -3f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier.weight(1f, fill = false).sizeIn(maxWidth = 216.dp, maxHeight = 216.dp).aspectRatio(1f)
                .onFocusChanged { focused = it.isFocused }
                .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(32.dp)) else Modifier)
                .pointerInput(threshold) {
                    val velocity = VelocityTracker()
                    var distance = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            recovery?.cancel()
                            distance = y
                            velocity.resetTracking()
                        },
                        onDragCancel = { settle(0f) },
                        onDragEnd = {
                            val speed = velocity.calculateVelocity().y
                            val launch = armed || (y < -threshold * .3f && speed < -950.dp.toPx())
                            settle(speed)
                            if (launch) currentAction()
                        }
                    ) { change, delta ->
                        change.consume()
                        velocity.addPosition(change.uptimeMillis, change.position)
                        val before = armed
                        distance += delta
                        y = when {
                            distance > 0f -> distance * .16f
                            distance < -threshold -> -threshold + (distance + threshold) * .16f
                            else -> distance
                        }
                        if (armed && !before) feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    }
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                    role = Role.Button, onClickLabel = "Start auto scan", onClick = start
                )
                .semantics { contentDescription = "Document scanner" },
            contentAlignment = Alignment.Center
        ) {
            PocketArt(
                "scan", Modifier.fillMaxSize().graphicsLayer {
                    translationY = y
                    if (motion) {
                        val lift = (-y / threshold).coerceIn(0f, 1f)
                        rotationZ = -5f * lift
                        scaleX = 1f + .045f * lift
                        scaleY = scaleX
                    }
                }
            )
        }
        if (caption) {
            Spacer(Modifier.height(12.dp))
            ScanCaption(armed)
        }
    }
}
