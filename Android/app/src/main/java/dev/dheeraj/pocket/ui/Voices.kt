package dev.dheeraj.pocket.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.*

@Composable
internal fun Voices(sound: PocketSound, back: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val touch = androidx.compose.ui.platform.LocalHapticFeedback.current
    var preview by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Header("Voices", back) {
            TextButton(back) { Text("Done") }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 28.dp)) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text("Pick a little voice", style = MaterialTheme.typography.headlineLarge)
                Text("Tap a friend to listen. They’ll speak when a file is saved while you’re here.",
                    style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                    modifier = Modifier.padding(top = 5.dp))
            }
            FilterStrip(Feedback.entries.map { it.label }, sound.mode.label) { choice ->
                sound.choose(Feedback.entries.first { it.label == choice })
                preview = ""
                sound.sample()
            }
            Column(Modifier.padding(horizontal = 18.dp, vertical = 19.dp).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(13.dp)) {
                for (group in CompanionVoice.entries.chunked(3)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        for (actor in group) {
                            key(actor) {
                                val selected = actor == sound.voice && sound.mode == Feedback.Voice
                                val lift by animateFloatAsState(if (selected) 1f else 0f,
                                    spring(dampingRatio = .76f, stiffness = 500f), label = "Your voice")
                                Box(Modifier.weight(1f).clip(RoundedCornerShape(20.dp))
                                    .then(if (selected) Modifier.background(c.primaryContainer) else Modifier)
                                    .selectable(selected, role = Role.RadioButton) {
                                        touch.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                                        sound.selectVoice(actor)
                                        preview = "“" + actor.line + "”"
                                    }.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        PocketArt(actor.art, Modifier.widthIn(max = 90.dp).fillMaxWidth(.89f).aspectRatio(1f)
                                            .graphicsLayer { translationY = -lift * 3.dp.toPx(); rotationZ = -lift * 7 })
                                        Text(actor.label, color = if (selected) c.primary else c.onSurface,
                                            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                                    }
                                    if (selected) Icon(Icons.Outlined.Check, null, tint = c.onPrimary,
                                        modifier = Modifier.align(Alignment.TopEnd).padding(end = 7.dp)
                                            .background(c.primary, CircleShape).size(22.dp).padding(3.dp))
                                }
                            }
                        }
                    }
                }
            }
            Text(preview.ifBlank { when (sound.mode) {
                Feedback.Quiet -> "App sounds are off."
                Feedback.Pop -> "Soft pops only."
                Feedback.Voice -> sound.voice.label + " is your voice."
                Feedback.Shuffle -> "A different voice each time."
            } }, color = c.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp))
        }
    }
}
