package dev.dheeraj.pocket.download.ui

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dheeraj.pocket.download.engine.DownloadRecord
import dev.dheeraj.pocket.download.engine.DownloadState
import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.Quality.Kind
import dev.dheeraj.pocket.download.engine.TransferProgress
import dev.dheeraj.pocket.download.engine.TransferProgress.Stage

@Composable
internal fun QueueRow(record: DownloadRecord, onAction: (DownloadRecord, QueueAction) -> Unit) {
    val saved = record.state == DownloadState.COMPLETED
    val largeText = LocalDensity.current.fontScale > 1.35f
    val colors = MaterialTheme.colorScheme
    val metadata = remember(record.qualityLabel, record.fileExtension, record.bytes) {
        facts(record.qualityLabel, record.fileExtension.uppercase(), record.bytes?.let(::formatBytes))
    }
    val action: (QueueAction) -> Unit = { onAction(record, it) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(21.dp)).background(colors.surfaceContainer)
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val open = if (saved) Modifier.clickable(
                onClickLabel = "Open file", role = Role.Button
            ) { action(QueueAction.Open) } else Modifier
            Row(
                Modifier.weight(1f).then(open).padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (record.source.isNotBlank()) {
                        Text(
                            record.source, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                        )
                    }
                    Text(
                        record.title.ifBlank { record.fileName ?: record.source },
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall
                    )
                    Text(metadata, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (!largeText) {
                    Spacer(Modifier.width(10.dp))
                    Thumbnail(record.thumbnail, record.kind == Kind.AUDIO, Modifier.size(68.dp, 64.dp))
                }
            }
            if (record.state.isActive) {
                IconButton(onClick = { action(QueueAction.Cancel) }) {
                    Icon(Icons.Outlined.Close, "Cancel download of ${record.title}", Modifier.size(21.dp))
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    RecordMenu(record, action)
                    if (saved && !largeText) {
                        IconButton(onClick = { action(QueueAction.Share) }, modifier = Modifier.size(44.dp)) {
                            Icon(Icons.Outlined.Share, "Share ${record.title}", Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        when (record.state) {
            DownloadState.RUNNING -> TransferStatus(record)
            DownloadState.QUEUED, DownloadState.WAITING_FOR_NETWORK -> {
                val status = if (record.state == DownloadState.QUEUED) "Queued" else "Waiting for a connection"
                Text(
                    status, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium
                )
            }
            DownloadState.FAILED, DownloadState.CANCELLED -> {
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (record.state == DownloadState.FAILED) {
                        MediaError((record.error ?: EngineError.UNKNOWN).message, Modifier.weight(1f))
                    } else {
                        Text(
                            "Cancelled", Modifier.weight(1f),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    if (record.error?.canRetry != false) {
                        TextButton(
                            onClick = { action(QueueAction.Retry) },
                            modifier = Modifier.semantics { contentDescription = "Retry ${record.title}" }
                        ) { Text("Retry") }
                    }
                }
            }
            DownloadState.COMPLETED -> Unit
        }
    }
}

@Composable
private fun RecordMenu(record: DownloadRecord, action: (QueueAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun choose(selected: QueueAction) {
        open = false
        action(selected)
    }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(44.dp)) {
            Icon(Icons.Outlined.MoreVert, "Options for ${record.title}", Modifier.size(20.dp))
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            if (record.state == DownloadState.COMPLETED) {
                DropdownMenuItem(text = { Text("Open") }, onClick = { choose(QueueAction.Open) })
                DropdownMenuItem(text = { Text("Share") }, onClick = { choose(QueueAction.Share) })
                if (record.kind == Kind.VIDEO) {
                    DropdownMenuItem(text = { Text("Video tools") }, onClick = { choose(QueueAction.Trim) })
                }
            }
            DropdownMenuItem(text = { Text("Remove from list") }, onClick = { choose(QueueAction.Remove) })
        }
    }
}

@Composable
private fun TransferStatus(record: DownloadRecord) {
    val progress = record.progress
    val started = remember(record.id, progress?.stage) { SystemClock.elapsedRealtime() }
    val showSpeed = SystemClock.elapsedRealtime() - started >= 2_000
    val status = remember(progress, showSpeed) { transferStatus(progress, showSpeed) }
    val fraction = progress?.fraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 16.dp)) {
        val line = Modifier.fillMaxWidth().height(3.dp).semantics { contentDescription = record.title }
        if (fraction == null) {
            LinearProgressIndicator(line, trackColor = colors.outlineVariant, strokeCap = StrokeCap.Round)
        } else {
            val animated = animateFloatAsState(fraction, tween(180), label = "Transfer")
            LinearProgressIndicator(
                progress = { animated.value }, modifier = line, trackColor = colors.outlineVariant,
                strokeCap = StrokeCap.Round, gapSize = 0.dp, drawStopIndicator = {}
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(status, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

/** Throughput is already smoothed by the engine. Never derive a percentage from a missing total. */
internal fun transferStatus(progress: TransferProgress?, showSpeed: Boolean): String {
    if (progress == null || progress.stage == Stage.PREPARING) return "Starting…"
    if (progress.stage == Stage.PROCESSING) return "Finishing…"
    val amount = progress.downloadedBytes?.takeIf { it >= 0 }?.let(::formatBytes)
    val total = progress.totalBytes?.takeIf { it > 0 }?.let(::formatBytes)
    val percent = progress.fraction?.takeIf { it.isFinite() }?.let { "${(100 * it).toInt().coerceIn(0, 100)}%" }
    val transferred = if (amount != null && total != null) "$amount of $total" else amount
    val speed = progress.bytesPerSecond?.takeIf { showSpeed && it > 0 }?.let { "${formatBytes(it)}/s" }
    val time = progress.etaSeconds?.takeIf { total != null && speed != null && it > 0 }?.let {
        when {
            it < 60 -> "$it s left"
            it < 3600 -> "${it / 60} min left"
            else -> "${it / 3600} h ${(it % 3600) / 60} min left"
        }
    }
    return facts(percent, transferred, speed, time).ifEmpty { "Downloading…" }
}
