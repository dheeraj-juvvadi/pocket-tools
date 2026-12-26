package dev.dheeraj.pocket.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal data class PhotoStory(val plan: PhotoCollection,val tiles: List<MediaTile>)

/** Each keyword is its own local search. Together they form one collection. */
internal suspend fun SiftSync.storyTiles(mac: Boolean,plan: PhotoCollection,limit: Int): List<MediaTile> =
    plan.keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(6)
        .flatMap { rankedGallery(mac,it,null,limit,0).items }
        .distinctBy { it.item.id }.sortedByDescending { it.item.date }

/** Suggestions without a matching picture never reach the screen. */
internal suspend fun SiftSync.photoStories(mac: Boolean,plans: List<PhotoCollection>): List<PhotoStory> =
    plans.distinctBy { it.id }.take(8).mapNotNull { plan ->
        val tiles = try { storyTiles(mac,plan,6) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { emptyList() }
        if (tiles.isEmpty()) null else PhotoStory(plan,tiles)
    }

/** Only the exposed frames are ranked. Opening the collection or swiping a
 * cover still uses every match in date order. */
internal fun PhotoStory.covers(): List<MediaTile> {
    val choices = tiles.sortedByDescending { it.coverRank() }.take(4)
    // The two wider cuts in the four-photo treatment are diagonally opposed.
    return if (plan.layout == "grid" && choices.size == 4)
        listOf(choices[0], choices[2], choices[3], choices[1]) else choices
}

/** Actual matches are the covers. The caption opens the collection, and a
 * tap on any of the exposed frames opens that photograph directly. */
@Composable
internal fun StoryDeck(stories: List<PhotoStory>, sync: SiftSync, modifier: Modifier = Modifier,
                       show: (PhotoStory) -> Unit, open: (PhotoStory, MediaTile) -> Unit) {
    val type = MaterialTheme.typography
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = if (stories.size == 1) (maxWidth - 32.dp).coerceAtMost(480.dp)
            else (maxWidth * .66f).coerceIn(196.dp, 300.dp)
        LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
            items(stories, key = { it.plan.id }) { story ->
                Box(Modifier.width(width).height(136.dp).clip(RoundedCornerShape(14.dp))) {
                    PhotoFrames(remember(story) { story.covers() }, story.plan.layout, sync, Modifier.matchParentSize()) { open(story, it) }
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .78f))))
                        .clickable(role = Role.Button, onClickLabel = "See collection") { show(story) }
                        .heightIn(min = 56.dp).padding(start = 12.dp, end = 8.dp, top = 14.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(story.plan.title, style = type.titleSmall, color = Color.White,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (story.plan.reason.isNotBlank()) Text(story.plan.reason,
                                color = Color.White.copy(alpha = .88f), style = type.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp), tint = Color.White)
                    }
                }
            }
        }
    }
}
