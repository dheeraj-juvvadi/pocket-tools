package dev.dheeraj.pocket.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val QuickOut = CubicBezierEasing(.23f, 1f, .32f, 1f)

@Composable
internal fun Welcome(store: PocketStore, onEnter: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < .5f
    val sound = store.sound
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val release = rememberCoroutineScope()
    val unpack = remember { Animatable(0f) }
    var busy by remember { mutableStateOf(false) }
    var pull by remember { mutableFloatStateOf(0f) }
    var returning by remember { mutableStateOf<Job?>(null) }
    val lift = remember { Animatable(0f) }
    val currentEnter by rememberUpdatedState(onEnter)
    val threshold = with(density) { 55.dp.toPx() }
    LaunchedEffect(Unit) {
        if (ValueAnimator.areAnimatorsEnabled()) {
            repeat(2) {
                lift.animateTo(1f, tween(1450, easing = FastOutSlowInEasing))
                lift.animateTo(0f, tween(1450, easing = FastOutSlowInEasing))
            }
        }
    }
    fun enter(skip: Boolean) {
        if (busy) return
        busy = true
        returning?.cancel()
        if (!skip) {
            haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
            sound.unpack()
        }
        release.launch {
            if (!skip && ValueAnimator.areAnimatorsEnabled()) unpack.animateTo(1f, tween(440, easing = LinearEasing))
            currentEnter()
        }
    }
    val background = if (dark) listOf(Color(0xFF0C0C0E),Color(0xFF1E1C1D),Color(0xFF111113),Color(0xFF151517))
        else listOf(Color(0xFFFCF8EE),Color(0xFFEEEDE7),Color(0xFFFFFDF7),Color(0xFFF9F5ED))
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.linearGradient(background)).safeDrawingPadding()) {
        val available = maxHeight
        val compact = available < 605.dp
        val scale = (maxWidth / 390.dp).coerceIn(.68f,1.24f)
        val side = minOf((available * .435f).coerceIn(192.dp, 364.dp), maxWidth * .88f)
        val short = compact || density.fontScale > 1.25f
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = available)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            IconButton({
                if (sound.mode == Feedback.Quiet) { sound.choose(Feedback.Voice); sound.sample() }
                else sound.choose(Feedback.Quiet)
            }, Modifier.align(Alignment.End).background(c.surface.copy(.78f), CircleShape)) {
                if (sound.mode == Feedback.Quiet) Icon(Icons.AutoMirrored.Outlined.VolumeOff, "Turn on voices")
                else Icon(Icons.AutoMirrored.Outlined.VolumeUp, "Mute voices")
            }
            Spacer(Modifier.weight(1.28f))
            val fontSize = (if (short) 65f else 91f) * scale / density.fontScale.coerceIn(1f, 2f)
            Text("Pocket", color = c.primary, fontFamily = PocketSerif, fontSize = fontSize.sp,
                letterSpacing = (-.063f * fontSize).sp, lineHeight = (fontSize*1.08f).sp,
                modifier = Modifier.graphicsLayer {
                    alpha = (1f - unpack.value * 2.5f).coerceAtLeast(0f)
                    translationY = -unpack.value * 24.dp.toPx()
                })
            Text("All your tools, tucked away.", textAlign = TextAlign.Center, color = c.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge, modifier = Modifier.graphicsLayer { alpha = (1f-unpack.value*3).coerceAtLeast(0f) })
            Spacer(Modifier.height(if (short) 10.dp else 28.dp))
            Box(Modifier.size(side).semantics { contentDescription = "Pull down or tap to open Pocket" }
                .draggable(
                    rememberDraggableState { change -> pull = (pull + change).coerceIn(-threshold*.22f,threshold*2f) },
                    orientation = Orientation.Vertical, enabled = !busy, startDragImmediately = returning?.isActive == true,
                    onDragStarted = { returning?.cancel() },
                    onDragStopped = { speed ->
                        if (pull >= threshold || (pull > 0f && speed > threshold * 8f)) enter(false)
                        else {
                            returning = release.launch {
                                animate(pull, 0f, initialVelocity = speed,
                                    animationSpec = spring(dampingRatio = .78f, stiffness = 440f)) { value, _ -> pull = value }
                                returning = null
                            }
                        }
                    }
                ).clickable(enabled = !busy, role = Role.Button, interactionSource = null, indication = null) { enter(false) },
                contentAlignment = Alignment.Center) {
                val layer = Modifier.fillMaxSize()
                Box(Modifier.align(Alignment.BottomCenter).offset(y = (-8).dp).fillMaxWidth(.78f).height(36.dp).graphicsLayer {
                    scaleY = .65f
                    alpha = 1f-unpack.value
                }.background(Brush.radialGradient(listOf(Color.Black.copy(.15f), Color.Transparent)), CircleShape))
                PocketArt(if (dark) "shade" else "lining", layer.graphicsLayer { alpha = 1f-unpack.value })
                listOf("photo","scan","video").forEachIndexed { n, art ->
                    PocketArt(art, Modifier.size(side*.31f).graphicsLayer {
                        val t = ((unpack.value - n*.069f) * 1.17f).coerceIn(0f,1f)
                        val step = QuickOut.transform(t)
                        val sign = (n-1).toFloat()
                        alpha = minOf(t*8, (1-t)*4, 1f)
                        translationY = (-1.81f + abs(sign)*.48f) * step * size.height
                        translationX = sign * size.width * 1.13f * step
                        rotationZ = sign * 22 * step
                    })
                }
                PocketArt(sound.voice.art, Modifier.size(side*.59f).align(Alignment.TopCenter).graphicsLayer {
                    translationY = -lift.value * 7.dp.toPx() - pull*.46f - QuickOut.transform(unpack.value)*size.height*.35f
                    rotationZ = -lift.value*3 + unpack.value*13f
                    alpha = minOf(1f,(1f-unpack.value)*2)
                })
                PocketArt(if (dark) "ember" else "pouch", layer.graphicsLayer {
                    translationY = pull + QuickOut.transform(unpack.value) * size.height * .25f
                    rotationZ = (pull / threshold) * 1.5f + unpack.value * 6f
                    alpha = 1f-unpack.value
                })
            }
            Spacer(Modifier.weight(1f))
            Column(Modifier.clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button) { enter(false) }
                .padding(horizontal = 26.dp, vertical = 10.dp).graphicsLayer { alpha = 1f-unpack.value },
                horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.ArrowDownward, null, tint = c.primary, modifier = Modifier.size(26.dp))
                Spacer(Modifier.height(8.dp))
                Text("Pull the pocket open", style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(if (short) 0.dp else 11.dp))
            TextButton({ enter(true) }) { Text("Skip", color = c.onSurfaceVariant) }
        }
    }
}
