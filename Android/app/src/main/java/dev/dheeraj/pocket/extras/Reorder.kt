package dev.dheeraj.pocket.extras

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.zIndex

private const val LIFT = 1.04f

/** Keeps a dragged grid item under the finger and swaps it with whatever it passes over. */
internal class ReorderState(val grid: LazyGridState) {
    var dragged by mutableStateOf<Any?>(null)
        private set
    private var origin = Offset.Zero
    private var travel by mutableStateOf(Offset.Zero)

    var canMove: (Any) -> Boolean = { false }
    var onMove: (from: Any, to: Any) -> Unit = { _, _ -> }
    var onLift: () -> Unit = {}

    private fun info(key: Any?) = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    fun start(key: Any) {
        origin = (info(key) ?: return).offset.toOffset()
        travel = Offset.Zero
        dragged = key
        onLift()
    }

    fun drag(amount: Offset) {
        // Finger movement arrives in the lifted item's own, slightly enlarged, coordinates.
        travel += amount * LIFT
        settle()
    }

    fun stop() {
        dragged = null
        travel = Offset.Zero
    }

    /** How far the item must be drawn from its place in the grid. */
    fun offsetOf(key: Any): Offset {
        if (key != dragged) return Offset.Zero
        val placed = info(key) ?: return Offset.Zero
        return origin + travel - placed.offset.toOffset()
    }

    private fun settle() {
        val key = dragged ?: return
        val item = info(key) ?: return
        val center = (origin + travel).round().let { it.copy(it.x + item.size.width / 2, it.y + item.size.height / 2) }
        val target = grid.layoutInfo.visibleItemsInfo.firstOrNull {
            it.key != key && canMove(it.key) &&
                center.x in it.offset.x..it.offset.x + it.size.width &&
                center.y in it.offset.y..it.offset.y + it.size.height
        } ?: return
        // The grid holds on to its first visible key, which would drag the whole view along with a swap.
        if (item.index == grid.firstVisibleItemIndex || target.index == grid.firstVisibleItemIndex) {
            grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
        }
        onMove(key, target.key)
    }

    /** Pixels to scroll this frame while the item is held near an edge. */
    fun edgePull(): Float {
        val item = info(dragged ?: return 0f) ?: return 0f
        val top = origin.y + travel.y
        val layout = grid.layoutInfo
        val zone = item.size.height * 0.35f
        val above = layout.viewportStartOffset + zone - top
        val below = top + item.size.height - (layout.viewportEndOffset - zone)
        return when {
            above > 0 -> -above.coerceAtMost(zone) * 0.12f
            below > 0 -> below.coerceAtMost(zone) * 0.12f
            else -> 0f
        }
    }

    suspend fun scrollAtEdges() {
        while (true) {
            withFrameNanos { }
            val pull = edgePull()
            if (pull != 0f && grid.scrollBy(pull) != 0f) settle()
        }
    }
}

@Composable
internal fun rememberReorder(canMove: (Any) -> Boolean, onLift: () -> Unit = {}, onMove: (from: Any, to: Any) -> Unit): ReorderState {
    val grid = rememberLazyGridState()
    val state = remember(grid) { ReorderState(grid) }
    val haptics = LocalHapticFeedback.current
    val lift by rememberUpdatedState(onLift)
    state.canMove = canMove
    state.onMove = { from, to -> haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onMove(from, to) }
    state.onLift = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); lift() }
    LaunchedEffect(state.dragged) { if (state.dragged != null) state.scrollAtEdges() }
    return state
}

/** Draws the item where the finger is. Put it before the item's own size and background. */
internal fun Modifier.reorderable(state: ReorderState, key: Any) = this
    .zIndex(if (state.dragged == key) 1f else 0f)
    .graphicsLayer {
        val offset = state.offsetOf(key)
        translationX = offset.x
        translationY = offset.y
        val lift = if (state.dragged == key) LIFT else 1f
        scaleX = lift
        scaleY = lift
    }

/** Starts the drag. A handle responds at once, a whole tile only after a long press so the grid can still scroll. */
internal fun Modifier.dragHandle(state: ReorderState, key: Any, immediate: Boolean) = pointerInput(state, key) {
    val onDrag = { change: PointerInputChange, amount: Offset -> change.consume(); state.drag(amount) }
    if (immediate) detectDragGestures({ state.start(key) }, state::stop, state::stop, onDrag)
    else detectDragGesturesAfterLongPress({ state.start(key) }, state::stop, state::stop, onDrag)
}

/** The same moves for people who use a screen reader or switch. */
internal fun Modifier.moveActions(index: Int, count: Int, move: (to: Int) -> Unit) = semantics {
    customActions = buildList {
        if (index > 0) add(CustomAccessibilityAction("Move earlier") { move(index - 1); true })
        if (index < count - 1) add(CustomAccessibilityAction("Move later") { move(index + 1); true })
    }
}

internal fun <T> MutableList<T>.move(from: Int, to: Int) {
    if (from != to && from in indices && to in indices) add(to, removeAt(from))
}
