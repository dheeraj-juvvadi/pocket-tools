package dev.dheeraj.pocket.intelligence

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ShortText
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.ui.ToolButton

/** The chosen contents are frozen before the system's file creation UI opens. */
internal data class TextCopy(val name: String, val content: String)

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun TextReader(
    image: Bitmap,
    original: String,
    saving: Boolean,
    copy: (String) -> Unit,
    save: (TextCopy) -> Unit,
    summarise: suspend (String) -> Highlights = { DocumentInsights.summarise(it) }
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var result by remember(original) { mutableStateOf<Highlights?>(null) }
    var summaryRequested by remember(original) { mutableStateOf(false) }
    val canSummarise = remember(original) { original.any(Char::isLetterOrDigit) }
    val originalScroll = rememberScrollState()
    val summaryScroll = rememberScrollState()
    val selection = result.takeIf { summaryRequested }
    val summarising = summaryRequested && result == null
    val output = selection?.text ?: original

    LaunchedEffect(summaryRequested, original) {
        if (summaryRequested && result == null) {
            result = summarise(original).takeIf { it.lines.isNotEmpty() }
            if (result == null) summaryRequested = false
        }
    }

    ReaderLayout(image) { inline ->
        FlowRow(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.Center,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (selection != null) "Summary" else "Original",
                style = type.titleMedium,
                modifier = Modifier.semantics { heading() }
            )
            TextButton(
                onClick = { summaryRequested = !summaryRequested },
                enabled = !saving && canSummarise
            ) {
                if (summarising) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(6.dp))
                } else if (!summaryRequested) {
                    Icon(Icons.AutoMirrored.Outlined.ShortText, null, Modifier.size(20.dp))
                    Spacer(Modifier.size(6.dp))
                }
                Text(
                    when {
                        summarising -> "Cancel"
                        selection != null -> "Show original"
                        result == null -> "Summarise"
                        else -> "Show summary"
                    }
                )
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        key(selection != null) {
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(if (selection == null) originalScroll else summaryScroll)
                    .padding(vertical = if (inline) 16.dp else 8.dp),
                verticalArrangement = Arrangement.spacedBy(if (inline) 16.dp else 8.dp)
            ) {
                if (inline && selection == null) SourceImage(image)
                if (selection != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ShortText, null, Modifier.size(18.dp), colors.primary)
                        Text(
                            if (selection.rankedByNano) "Key lines · Gemini Nano" else "Key lines · On device",
                            color = colors.onSurfaceVariant, style = type.labelMedium,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                    }
                }
                SelectionContainer {
                    Text(output, style = type.bodyLarge, modifier = Modifier.fillMaxWidth())
                }
                if (inline && selection != null) SourceImage(image)
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        ReaderActions(
            copyLabel = if (selection == null) "Copy all" else "Copy summary",
            copy = { copy(output) },
            canSave = !saving && !summarising,
            save = {
                val stem = selection?.fileStem ?: DocumentInsights.suggestName(original)
                val name = if (selection == null) "$stem.txt" else "$stem - Summary.txt"
                save(TextCopy(name, output))
            }
        )
    }
}

@Composable
private fun ReaderLayout(image: Bitmap, content: @Composable ColumnScope.(inline: Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        if (maxWidth >= 560.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                SourceImage(image, Modifier.weight(.77f).fillMaxHeight().padding(vertical = 12.dp))
                Column(Modifier.weight(1f)) { content(false) }
            }
        } else {
            Column { content(true) }
        }
    }
}

@Composable
private fun SourceImage(image: Bitmap, modifier: Modifier = Modifier.fillMaxWidth().heightIn(max = 204.dp)) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Image(
            image.asImageBitmap(), "Selected image",
            Modifier.aspectRatio(image.width.toFloat() / image.height).clip(MaterialTheme.shapes.medium)
        )
    }
}

@Composable
private fun ReaderActions(copyLabel: String, copy: () -> Unit, canSave: Boolean, save: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        if (maxWidth < 286.dp * LocalDensity.current.fontScale) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                ToolButton(copyLabel, Icons.Outlined.ContentCopy, copy, Modifier.fillMaxWidth())
                TextButton(save, enabled = canSave) { Text("Save .txt") }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ToolButton(copyLabel, Icons.Outlined.ContentCopy, copy, Modifier.weight(1f))
                TextButton(save, enabled = canSave) { Text("Save .txt") }
            }
        }
    }
}
