package dev.dheeraj.pocket.download.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.Quality.Kind
import dev.dheeraj.pocket.ui.PocketArt

@Composable
internal fun ColumnScope.MediaDetails(
    session: PickerSession, back: () -> Unit, onSave: () -> Unit, onSource: () -> Unit
) {
    val collection = session.collection ?: return
    val index = session.selected.firstOrNull() ?: 0
    val item = session.rows[index].item
    val title = if (session.selected.size > 1) collection.title else item.title
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val split = maxWidth >= 600.dp && maxHeight < 520.dp
        // Keep every quality target above the pinned save action when larger type needs a second footer line.
        val compact = !split && (maxHeight < 590.dp || (maxHeight < 704.dp && LocalDensity.current.fontScale >= 1.25f))
        val coverHeight = if (split) maxHeight else {
            (maxHeight - 416.dp).coerceIn(minOf(214.dp, maxWidth * .55f), maxWidth * .85f)
        }
        val source: @Composable () -> Unit = {
            SourceCover(
                item, title, session.rows.size, session.selected.size, collection.hasMore,
                coverHeight, compact, back, onSource
            )
        }
        if (split) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(.45f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    source()
                }
                Column(Modifier.weight(.55f).fillMaxHeight()) {
                    FormatPane(session, onSource, compact = true)
                    SaveBar(session, onSave, compact = true)
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                FormatPane(session, onSource, compact = compact, source = source)
                SaveBar(session, onSave, compact = compact)
            }
        }
    }
}

@Composable
private fun ColumnScope.FormatPane(
    session: PickerSession, onSource: () -> Unit, compact: Boolean, source: (@Composable () -> Unit)? = null
) {
    val choice = session.choice
    val options = session.choices
    val audio = remember(options) { options.indexOfFirst { it.level.kind == Kind.AUDIO } }
    val videos = remember(options) { options.filter { it.level.kind == Kind.VIDEO } }
    val hasRuler = videos.size > 1
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val height = maxHeight
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = height),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            source?.invoke()
            Spacer(Modifier.weight(1f))
            if (choice == null) {
                PendingChoices(session, onSource)
            } else {
                var lastVideo by remember(options) { mutableIntStateOf(session.defaultVideo) }
                if (audio >= 0 && videos.isNotEmpty()) {
                    MediaMode(choice.level.kind == Kind.AUDIO, compact) { sound ->
                        if (sound) {
                            lastVideo = session.index
                            session.choose(audio)
                        } else {
                            session.choose(lastVideo)
                        }
                    }
                }
                Reading(choice, compact)
                // Keep the control close to the readout even on tall displays.
                if (hasRuler) {
                    Spacer(Modifier.weight(.45f))
                    if (choice.level.kind == Kind.AUDIO) {
                        AudioComparison(choice, options[lastVideo])
                    } else {
                        QualityRuler(videos, videos.indexOf(choice), onChoose = { selected ->
                            session.choose(options.indexOf(videos[selected]))
                        })
                    }
                }
                SelectionNote(session, choice, audioMissing = session.wantsAudio && audio < 0)
            }
            if (!hasRuler) Spacer(Modifier.weight(1f))
        }
    }
}

/** Use actual sizes in the same space as the video dial. No fabricated audio waveform. */
@Composable
private fun AudioComparison(audio: QualityChoice, video: QualityChoice) {
    val colors = MaterialTheme.colorScheme
    val soundSize = audio.size.bytes
    val videoSize = video.size.bytes
    Column(
        Modifier.fillMaxWidth().heightIn(min = 119.dp).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
    ) {
        if (soundSize == null || videoSize == null || maxOf(soundSize, videoSize) <= 0) {
            Text(
                "Sound only", Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
            )
        } else {
            val largest = maxOf(soundSize, videoSize).toFloat()
            for (entry in listOf(audio, video)) {
                val ratio = (entry.size.bytes ?: 0L) / largest
                val color = if (entry === audio) colors.primary else colors.onSurfaceVariant
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            if (entry === audio) "Audio only" else "${entry.reading} video",
                            style = MaterialTheme.typography.labelMedium, color = color
                        )
                        Text(entry.size.label, style = MaterialTheme.typography.labelMedium, color = color)
                    }
                    Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                        val rtl = layoutDirection == LayoutDirection.Rtl
                        val start = Offset(if (rtl) size.width else 0f, center.y)
                        val end = Offset(if (rtl) 0f else size.width, center.y)
                        drawLine(colors.outlineVariant, start, end, size.height)
                        drawLine(color, start, start + (end - start) * ratio, size.height)
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaMode(audio: Boolean, compact: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val progress = animateFloatAsState(if (audio) 1f else 0f, tween(150), label = "Media mode")
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    Box(
        Modifier.padding(top = if (compact) 0.dp else 12.dp).width(174.dp * scale),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.matchParentSize().padding(vertical = 5.dp)
                .clip(CircleShape).background(colors.surfaceContainer)
                .border(.75.dp, colors.outlineVariant, CircleShape).padding(3.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                Modifier.fillMaxHeight().fillMaxWidth(.5f).graphicsLayer {
                    translationX = size.width * progress.value * if (rtl) -1 else 1
                }.clip(CircleShape).background(colors.surface)
                    .border(.75.dp, colors.onSurface.copy(alpha = .12f), CircleShape)
            )
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp).selectableGroup()) {
            for (sound in listOf(false, true)) {
                val active = audio == sound
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .clip(CircleShape).selectable(selected = active, role = Role.Tab) {
                            if (!active) onChange(sound)
                        }.padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (sound) "Audio" else "Video", style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (active) colors.onSurface else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private val bitRate = Regex("""\b(\d+)\s*kbps\b""", RegexOption.IGNORE_CASE)

@Composable
private fun Reading(choice: QualityChoice, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val width = LocalWindowInfo.current.containerSize.width
    val size = when {
        compact -> 48.sp
        width < with(LocalDensity.current) { 380.dp.roundToPx() } -> 54.sp
        else -> 60.sp
    }
    val rate = if (choice.level.kind == Kind.AUDIO) bitRate.find(choice.description)?.groupValues?.get(1) else null
    val suffix = when {
        rate != null -> " kbps"
        choice.reading.endsWith("p") -> "p"
        choice.reading.endsWith("K") -> "K"
        else -> ""
    }
    val digits = rate ?: choice.reading.removeSuffix(suffix)
    val reveal = remember { Animatable(1f) }
    LaunchedEffect(choice) {
        reveal.snapTo(.74f)
        reveal.animateTo(1f, tween(120))
    }
    Text(
        buildAnnotatedString {
            append(digits)
            withStyle(SpanStyle(fontSize = .50.em, color = colors.secondary, letterSpacing = (-.025).em)) {
                append(suffix)
            }
        },
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp).graphicsLayer {
            alpha = reveal.value
            translationY = (1f - reveal.value) * 12.dp.toPx()
        },
        maxLines = 1, autoSize = TextAutoSize.StepBased(26.sp, size, 2.sp),
        style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.Medium, letterSpacing = (-.045).em, lineHeight = 1.12.em,
            fontFeatureSettings = "pnum"
        )
    )
    Text(
        choice.formatDetails, Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
        color = colors.onSurfaceVariant, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium
    )
}

@Composable
private fun PendingChoices(session: PickerSession, onSource: () -> Unit) {
    val failed = session.selected.firstOrNull { session.rows[it].error != null }
    val error = failed?.let { session.rows[it].error }
    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            session.selected.isEmpty() -> TextButton(onClick = onSource) { Text("Choose videos") }
            error != null -> {
                MediaError(error.message)
                if (error.canRetry) {
                    TextButton(onClick = { session.retry(failed) }) { Text("Try again") }
                }
                TextButton(onClick = onSource) { Text(if (session.rows.size == 1) "Edit link" else "Choose videos") }
            }
            else -> {
                val ready = session.selected.count { session.rows[it].ready }
                val progress = if (session.selected.size > 1) " · $ready of ${session.selected.size}" else ""
                Text("Checking formats$progress", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                TextButton(onClick = {
                    if (session.rows.size == 1) session.changeLink() else {
                        session.select(session.selected.filterTo(mutableSetOf()) { session.rows[it].ready })
                        onSource()
                    }
                }) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun SelectionNote(session: PickerSession, choice: QualityChoice, audioMissing: Boolean) {
    val screen = LocalWindowInfo.current.containerSize
    val shortSide = minOf(screen.width, screen.height)
    val note = facts(
        if (audioMissing) "Audio alone isn’t available for this selection." else null,
        when {
            choice.extractsAudio -> {
                val size = choice.sourceBytes?.let { " (${formatBytes(it)})" }.orEmpty()
                if (choice.picks.size == 1) "Downloads the video$size and saves only the sound."
                else "Downloads the source videos to save their sound."
            }
            choice.size.bytes == null -> "Size unknown"
            else -> null
        },
        if (choice.limits.isNotEmpty()) choice.consequence(session.choices, shortSide) else null
    )
    if (note.isNotEmpty() || session.choices.any { it.limits.isNotEmpty() || it.size.bytes == null }) {
        Text(
            note, Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun SaveBar(session: PickerSession, save: () -> Unit, compact: Boolean) {
    val context = LocalContext.current
    val choice = session.choice
    val free = remember(session.freeBytes) { session.freeBytes?.let(::formatBytes) }
    val message = when {
        session.tooLarge && choice != null -> "Needs ${formatBytes(choice.spaceRequired)} including temporary files. $free free."
        else -> session.submitError
    }
    val verb = when {
        session.saving -> "Saving…"
        session.selected.size > 1 -> "Save ${session.selected.size}"
        session.wantsAudio && choice?.level?.kind == Kind.VIDEO -> "Save video"
        choice?.level?.kind == Kind.AUDIO -> "Save audio"
        else -> "Save"
    }
    val button = facts(verb, choice?.size?.takeIf { it.bytes != null && !session.saving }?.label)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = if (compact) 8.dp else 16.dp)) {
        if (message != null) {
            MediaError(message)
            if (message == EngineError.STORAGE_PERMISSION.message) {
                TextButton(onClick = { context.openStorageSettings() }) { Text("Open settings") }
            }
            Spacer(Modifier.height(12.dp))
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stack = maxWidth < 308.dp * LocalDensity.current.fontScale || button.length > 21
            if (stack) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Destination(free, inline = true)
                    MediaAction(button, Icons.Outlined.Download, save, Modifier.fillMaxWidth(), session.canQueue)
                }
            } else {
                Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Destination(free, Modifier.weight(1f))
                    MediaAction(button, Icons.Outlined.Download, save, Modifier.widthIn(min = 158.dp), session.canQueue)
                }
            }
        }
    }
}

@Composable
private fun Destination(free: String?, modifier: Modifier = Modifier, inline: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PocketArt("folder", Modifier.size(if (inline) 24.dp else 32.dp))
        if (inline) {
            Text(facts("Downloads", free?.let { "$it free" }), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        } else Column {
            Text("Downloads", style = MaterialTheme.typography.labelMedium, color = colors.onSurface)
            if (free != null) Text("$free free", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
