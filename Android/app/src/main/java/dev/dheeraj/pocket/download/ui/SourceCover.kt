package dev.dheeraj.pocket.download.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FilterNone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dheeraj.pocket.download.engine.MediaItem
import dev.dheeraj.pocket.download.engine.MovieProbe
import dev.dheeraj.pocket.download.engine.Quality
import dev.dheeraj.pocket.ui.PocketArt

@Composable
internal fun SourceCover(
    item: MediaItem, title: String, count: Int, selectedCount: Int, hasMore: Boolean, height: Dp,
    compact: Boolean, back: () -> Unit, onSource: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val probe = remember(item) { if (item.thumbnail.isNullOrBlank()) MovieProbe.forItem(item) else null }
    val cover = rememberArtwork(item.thumbnail, large = true, probe = probe)
    val opacity = animateFloatAsState(if (cover != null) 1f else 0f, tween(160), label = "Cover")
    val selection = if (count > 1) "Choose videos" else "Edit link"
    val duration = if (selectedCount == 1) mediaTime(item.durationSeconds) else null
    val countLabel = if (hasMore) "$count+ videos" else "$count videos"
    val noPoster = item.thumbnail.isNullOrBlank() && probe == null
    val frame = when {
        compact -> 104.dp
        noPoster -> 168.dp
        else -> (height - 88.dp).coerceAtLeast(144.dp)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = if (compact) 8.dp else 12.dp)) {
        Box(
            Modifier.fillMaxWidth().height(frame).clip(RoundedCornerShape(24.dp))
                .background(if (noPoster) colors.background else colors.surfaceContainer)
                .clickable(onClickLabel = selection, role = Role.Button, onClick = onSource)
                .semantics { contentDescription = title.ifBlank { item.source } },
            contentAlignment = Alignment.Center
        ) {
            if (cover != null) {
                Image(
                    cover, null, Modifier.matchParentSize().graphicsLayer { alpha = opacity.value },
                    contentScale = ContentScale.Crop
                )
            } else {
                val audio = item.qualities.firstOrNull()?.kind == Quality.Kind.AUDIO
                PocketArt(
                    if (audio) "audio" else "video",
                    Modifier.size(if (compact) 88.dp else 120.dp).align(if (noPoster) Alignment.BottomCenter else Alignment.Center)
                )
            }
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(if (noPoster) 0.dp else 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
            ) {
                MediaBack(back)
                Box(
                    Modifier.heightIn(min = 44.dp).clip(CircleShape)
                        .clickable(onClickLabel = selection, role = Role.Button, onClick = onSource),
                    contentAlignment = Alignment.Center
                ) {
                    if (compact && count == 1) {
                        Icon(
                            Icons.Outlined.Edit, selection,
                            Modifier.size(44.dp).background(colors.surfaceContainer, CircleShape).padding(12.dp)
                        )
                    } else {
                        Row(
                            Modifier.clip(CircleShape).background(colors.surfaceContainer)
                                .padding(horizontal = 13.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(if (count > 1) Icons.Outlined.FilterNone else Icons.Outlined.Edit, null, Modifier.size(15.dp))
                            Spacer(Modifier.width(7.dp))
                            Text(if (count > 1) countLabel else "Edit link", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .clickable(onClickLabel = selection, role = Role.Button, onClick = onSource)
                .padding(top = if (compact) 8.dp else 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                title.ifBlank { item.source }, Modifier.semantics { heading() },
                maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                style = if (compact) MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 24.sp)
                    else MaterialTheme.typography.titleLarge
            )
            val detail = if (selectedCount > 1) "$selectedCount of $count selected" else item.source
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    detail, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant
                )
                if (duration != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(duration, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
