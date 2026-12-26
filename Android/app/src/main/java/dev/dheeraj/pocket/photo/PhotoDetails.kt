package dev.dheeraj.pocket.photo

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A small, actual proof of this crop or a preset on this same source, including during export. */
@Composable
internal fun EditedThumbnail(
    editor: PhotoSession, size: Dp, recipe: PhotoRecipe = editor.recipe, modifier: Modifier = Modifier
) {
    val source = editor.source ?: return
    val proof by produceState<Bitmap?>(null, source, recipe) {
        value = try {
            withContext(Dispatchers.Default) { PhotoFiles.proof(source, recipe) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }
    val fallback = if (recipe == editor.recipe) editor.preview?.image else null
    val thumbnail = proof ?: fallback
    Box(modifier.size(size).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
        if (thumbnail != null) {
            Image(
                bitmap = remember(thumbnail) { thumbnail.asImageBitmap() }, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()
            )
        }
    }
}

internal fun Grade.summary(): String {
    val count = values.size + mixer.size + if (curve != linearCurve) 1 else 0
    return buildList {
        if (look != Look.None) add("${look.label} $amount%")
        if (count != 0) add(if (count == 1) "1 adjustment" else "$count adjustments")
    }.joinToString("   ·   ")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoDetailsSheet(editor: PhotoSession, onDismiss: () -> Unit) {
    val source = editor.source ?: return
    val hist = editor.preview?.histogram ?: return
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text("Photo details", style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                EditedThumbnail(editor, 74.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(source.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text("Original   ·   ${source.size.label} px",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    if (editor.outputSize != source.size) {
                        Text("Crop   ·   ${editor.outputSize?.label} px",
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Text("Preview histogram", style = MaterialTheme.typography.titleLarge)
            LiveHistogram(hist, Modifier.fillMaxWidth().height(126.dp))
            val bands = remember(hist) {
                val total = hist.luma.sum().coerceAtLeast(1)
                listOf("Shadows" to (0..84), "Midtones" to (85..169), "Highlights" to (170..255)).map { (name, range) ->
                    val value = range.sumOf { hist.luma[it] } * 100.0 / total
                    Triple(name, "${range.first}–${range.last}", String.format(Locale.US, "%.1f%%", value))
                }
            }
            bands.forEach { (name, range, amount) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(range, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Text(amount, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}
