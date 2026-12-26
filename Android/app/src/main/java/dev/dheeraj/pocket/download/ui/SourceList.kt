package dev.dheeraj.pocket.download.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.download.engine.Quality.Kind

@Composable
internal fun ColumnScope.SourceList(
    session: PickerSession, back: () -> Unit, onApply: () -> Unit, onEdit: () -> Unit
) {
    val rows = session.rows
    val colors = MaterialTheme.colorScheme
    val selected = session.selected
    val failed = selected.filterTo(mutableSetOf()) { rows[it].error != null }
    val choice = session.choice
    MediaHeader("Choose videos", back) {
        IconButton(
            onClick = onEdit, modifier = Modifier.size(44.dp).background(colors.surfaceContainer, CircleShape)
        ) {
            Icon(Icons.Outlined.Edit, "Edit link", Modifier.size(20.dp))
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val limited = session.collection?.hasMore == true
        Text(
            if (limited) "First ${rows.size} videos" else "${rows.size} videos",
            Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant
        )
        TextButton(onClick = { session.select(rows.indices.toSet()) }, enabled = selected.size < rows.size) {
            Text("Select all")
        }
        TextButton(onClick = { session.select(emptySet()) }, enabled = selected.isNotEmpty()) { Text("Clear") }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
        itemsIndexed(rows, key = { index, _ -> index }) { index, row ->
            SourceRow(row, index in selected, choice?.picks?.get(index), choice?.limits?.get(index),
                toggle = { session.toggle(index) }, retry = { session.retry(index) })
        }
    }
    HorizontalDivider(color = colors.outlineVariant, thickness = .5.dp)
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (failed.isNotEmpty()) {
            TextButton(onClick = { session.select(selected - failed) }) {
                Text("Skip unavailable · ${failed.size}")
            }
        }
        val count = selected.size
        val size = choice?.size?.label
        val summary = when {
            count == 0 -> "Choose at least one video"
            failed.isNotEmpty() -> "${failed.size} unavailable"
            choice == null -> "Checking formats · ${selected.count { rows[it].ready }} of $count"
            else -> facts("$count selected", choice.reading, size)
        }
        Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        MediaAction(
            "Use selection", Icons.Outlined.Check, onApply,
            Modifier.align(Alignment.End), enabled = choice != null
        )
    }
}

@Composable
private fun SourceRow(
    row: PickRow, selected: Boolean, pick: MediaPick?, limit: String?, toggle: () -> Unit, retry: () -> Unit
) {
    val item = row.item
    val colors = MaterialTheme.colorScheme
    val largeText = LocalDensity.current.fontScale > 1.35f
    val status = when {
        selected && row.error == null && !row.ready -> "Checking formats…"
        pick != null -> facts(limit ?: pick.quality.label, pick.quality.formatName, pick.size.label)
        else -> null
    }
    val tint = animateColorAsState(
        if (selected) lerp(colors.surfaceContainer, colors.primary, .075f) else colors.surfaceContainer,
        tween(130), label = "Selected source"
    )
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(21.dp)).background(tint.value)
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 84.dp)
                .toggleable(selected, role = Role.Checkbox) { toggle() }
                .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(23.dp).clip(CircleShape).then(
                    if (selected) Modifier.background(colors.primary)
                    else Modifier.border(1.5.dp, colors.outline, CircleShape)
                ), contentAlignment = Alignment.Center
            ) {
                if (selected) Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = colors.onPrimary)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    item.title.ifBlank { item.source }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall
                )
                val details = facts(mediaTime(item.durationSeconds), status)
                if (details.isNotBlank()) {
                    Text(details, style = MaterialTheme.typography.bodySmall,
                        color = if (limit != null) colors.primary else colors.onSurfaceVariant)
                }
                if (row.error != null) MediaError(row.error.message)
            }
            if (!largeText) {
                Spacer(Modifier.width(10.dp))
                Thumbnail(item.thumbnail, pick?.quality?.kind == Kind.AUDIO, Modifier.size(72.dp, 64.dp))
            }
        }
        if (selected && row.error?.canRetry == true) {
            TextButton(onClick = retry, modifier = Modifier.padding(start = 12.dp)) { Text("Try again") }
        }
    }
}
