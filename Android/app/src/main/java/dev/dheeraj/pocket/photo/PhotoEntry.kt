package dev.dheeraj.pocket.photo

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.PocketArt
import dev.dheeraj.pocket.ui.ToolButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val PhotoEaseOut = CubicBezierEasing(.23f, 1f, .32f, 1f)

/** Use only for the first appearance of an object or a finished file, never for live edit frames. */
@Composable
internal fun Modifier.photoEntrance(): Modifier {
    val enter = remember { Animatable(if (ValueAnimator.areAnimatorsEnabled()) 0f else 1f) }
    LaunchedEffect(Unit) { enter.animateTo(1f, tween(200, easing = PhotoEaseOut)) }
    return graphicsLayer {
        alpha = enter.value
        translationY = (1f - enter.value) * 12.dp.toPx()
        scaleX = .95f + .05f * enter.value
        scaleY = scaleX
    }
}

@Composable
private fun CameraPick(size: Dp, loading: Boolean, onPick: () -> Unit) {
    val density = LocalDensity.current
    val threshold = with(density) { 48.dp.toPx() }
    val haptics = LocalHapticFeedback.current
    val open by rememberUpdatedState(onPick)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<Job?>(null) }
    val press by animateFloatAsState(if (pressed) .97f else 1f,
        tween(160, easing = PhotoEaseOut), label = "Camera press")
    var pull by remember { mutableFloatStateOf(0f) }
    val drag = rememberDraggableState { delta ->
        val next = (pull + delta).coerceIn(-threshold * 1.5f, threshold * .16f)
        if (pull > -threshold && next <= -threshold) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        pull = next
    }
    Box(
        Modifier.size(size).photoEntrance().graphicsLayer {
            translationY = pull
            rotationZ = 4f * pull / threshold
            scaleX = press
            scaleY = press
        }.then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(28.dp)) else Modifier)
            .semantics { contentDescription = "Choose a photo" }
            .draggable(
                state = drag, orientation = Orientation.Vertical, enabled = !loading,
                onDragStarted = { release?.cancel() },
                onDragStopped = { speed ->
                    if (pull <= -threshold || speed < -500 * density.density) open()
                    release = scope.launch {
                        animate(pull, 0f, initialVelocity = speed.coerceIn(-threshold * 6f, threshold * 6f),
                            animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy,
                                stiffness = Spring.StiffnessMediumLow)) { value, _ -> pull = value }
                    }
                }
            )
            .clickable(interactionSource = interaction, indication = null, enabled = !loading,
                role = Role.Button, onClickLabel = "Open photos", onClick = onPick)
    ) {
        PocketArt("photo", Modifier.fillMaxSize())
    }
}

@Composable
internal fun PhotoEntry(
    loading: Boolean, message: String?, onGallery: () -> Unit, onFiles: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val title = when {
        loading -> "Opening photo"
        message != null -> "Try another photo"
        else -> "Choose a photo"
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val wide = maxWidth >= 560.dp && maxWidth > maxHeight
        val art = if (wide) (maxWidth * .32f).coerceIn(138.dp, 242.dp) else
            (maxHeight * .3f).coerceIn(128.dp, 222.dp)
        val copy: @Composable () -> Unit = {
            Column(
                Modifier.widthIn(max = 350.dp).fillMaxWidth(),
                horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val alignment = if (wide) TextAlign.Start else TextAlign.Center
                Text(title, style = MaterialTheme.typography.headlineLarge, color = colors.primary,
                    textAlign = alignment, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 16.dp))
                } else {
                    Text(message ?: "Edit a copy and keep the original.",
                        style = MaterialTheme.typography.bodyMedium, textAlign = alignment,
                        color = if (message != null) colors.error else colors.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Spacer(Modifier.height(4.dp))
                    ToolButton("Open photos", Icons.Outlined.PhotoLibrary, onGallery,
                        modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = onFiles, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(16.dp)) {
                        Icon(Icons.Outlined.FolderOpen, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Browse files")
                    }
                }
            }
        }
        val content = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp)
        if (wide) {
            Row(content, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                CameraPick(art, loading, onGallery)
                Box(Modifier.weight(1f)) { copy() }
            }
        } else {
            Column(content, horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp)) {
                CameraPick(art, loading, onGallery)
                copy()
            }
        }
    }
}
