package dev.dheeraj.pocket.download.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.dheeraj.pocket.download.engine.EngineError
import dev.dheeraj.pocket.download.engine.EngineException
import dev.dheeraj.pocket.download.engine.MediaCollection
import dev.dheeraj.pocket.download.engine.MediaItem
import dev.dheeraj.pocket.download.engine.Quality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal interface PickerSource {
    suspend fun inspect(text: String): MediaCollection
    suspend fun resolve(item: MediaItem): MediaItem
    suspend fun availableBytes(): Long?
    suspend fun enqueue(pick: MediaPick)
}

internal data class PickRow(val item: MediaItem, val error: EngineError? = null) {
    val ready: Boolean get() = item.qualities.isNotEmpty()
}

/** One visit to the picker. Only the engine owns a transfer once enqueue has accepted it. */
internal class PickerSession(
    parent: CoroutineScope,
    private val source: PickerSource,
    initialLink: String?,
    val initialAudio: Boolean,
    private val preferredHeight: Int,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val permits = Semaphore(2)
    private val resolving = mutableMapOf<Int, Job>()
    private var preparing: Job? = null
    private var previous: QualityLevel? = null
    private var originalLink: String? = null

    var text by mutableStateOf(initialLink.orEmpty().trim())
        private set
    var reading by mutableStateOf(false)
        private set
    var linkError by mutableStateOf<EngineError?>(null)
        private set
    var collection by mutableStateOf<MediaCollection?>(null)
        private set
    var rows by mutableStateOf<List<PickRow>>(emptyList())
        private set
    var selected by mutableStateOf<Set<Int>>(emptySet())
        private set
    var choices by mutableStateOf<List<QualityChoice>>(emptyList())
        private set
    var index by mutableIntStateOf(0)
        private set
    var freeBytes by mutableStateOf<Long?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var queued by mutableStateOf(false)
        private set
    var submitError by mutableStateOf<String?>(null)
        private set

    val wantsAudio: Boolean get() = previous?.kind == Quality.Kind.AUDIO || previous == null && initialAudio
    val choice: QualityChoice? get() = choices.getOrNull(index)
    val tooLarge: Boolean get() = (choice?.spaceRequired ?: 0L) > (freeBytes ?: Long.MAX_VALUE)
    val defaultVideo: Int get() = choices.preferredIndex(preferredHeight, false)
    val canQueue: Boolean get() = choice != null && !tooLarge && !saving && !queued

    init {
        if (text.isNotEmpty()) inspect(text)
    }

    fun edit(value: String, error: EngineError? = null) {
        text = value
        linkError = error
    }

    fun cancelEdit() {
        originalLink?.let { edit(it) }
    }

    fun changeLink() {
        if (saving) return
        scope.coroutineContext.cancelChildren()
        resolving.clear()
        previous = null
        originalLink = null
        reading = false
        linkError = null
        submitError = null
        collection = null
        rows = emptyList()
        selected = emptySet()
        choices = emptyList()
    }

    fun inspect(input: String) {
        if (saving || queued) return
        changeLink()
        edit(input.trim())
        originalLink = text
        reading = true
        scope.launch { refreshSpace() }
        scope.launch {
            try {
                val result = source.inspect(text)
                ensureActive()
                if (result.items.isEmpty()) throw EngineException(EngineError.NO_MEDIA)
                collection = result
                rows = result.items.map(::PickRow)
                select(setOf(0))
            } catch (failure: Exception) {
                ensureActive()
                linkError = failure.userError()
            }
            reading = false
        }
    }

    suspend fun refreshSpace() {
        freeBytes = source.availableBytes()
    }

    fun toggle(index: Int) {
        if (index !in rows.indices) return
        select(if (index in selected) selected - index else selected + index)
    }

    fun select(indices: Set<Int>) {
        if (saving || queued) return
        val next = indices.filterTo(sortedSetOf()) { it in rows.indices }
        if (selected == next) return
        for (index in selected - next) resolving.remove(index)?.cancel()
        selected = next
        submitError = null
        rebuildChoices()
        for (index in next) {
            if (!rows[index].ready && rows[index].error == null && resolving[index]?.isActive != true) {
                resolve(index)
            }
        }
    }

    fun retry(index: Int) {
        if (saving || index !in selected || rows[index].error?.canRetry != true) return
        update(index, PickRow(rows[index].item))
        resolve(index)
    }

    private fun resolve(index: Int) {
        val original = rows[index].item
        resolving[index] = scope.launch {
            val row = try {
                val resolved = permits.withPermit { source.resolve(original) }
                if (resolved.qualities.isEmpty()) throw EngineException(EngineError.NO_MEDIA)
                PickRow(resolved)
            } catch (failure: Exception) {
                PickRow(original, failure.userError())
            }
            ensureActive()
            if (index in selected) update(index, row)
        }
    }

    private fun update(index: Int, row: PickRow) {
        rows = rows.toMutableList().apply { this[index] = row }
        rebuildChoices()
    }

    private fun rebuildChoices() {
        preparing?.cancel()
        choices = emptyList()
        if (selected.isEmpty() || selected.any { !rows[it].ready }) return
        val items = selected.associateWith { rows[it].item }
        preparing = scope.launch {
            val options = withContext(Dispatchers.Default) { qualityChoices(items) }
            index = options.preferredIndex(preferredHeight, initialAudio, previous)
            choices = options
        }
    }

    fun choose(newIndex: Int) {
        if (saving || newIndex !in choices.indices) return
        index = newIndex
        previous = choices[newIndex].level
        submitError = null
    }

    fun storageDenied() {
        submitError = EngineError.STORAGE_PERMISSION.message
    }

    fun enqueue() {
        if (!canQueue) return
        val batch = choice?.picks?.values ?: return
        saving = true
        submitError = null
        scope.launch {
            val accepted = mutableSetOf<Int>()
            try {
                refreshSpace()
                if (tooLarge) return@launch
                for (pick in batch) {
                    ensureActive()
                    source.enqueue(pick)
                    accepted += pick.index
                }
                queued = true
            } catch (error: Exception) {
                ensureActive()
                val problem = error.userError()
                if (accepted.isNotEmpty()) {
                    selected -= accepted
                    rebuildChoices()
                }
                submitError = if (accepted.isEmpty()) problem.message
                    else "${accepted.size} queued. ${problem.message}"
            } finally {
                saving = false
            }
        }
    }

    fun close() = scope.cancel()
}

private fun Exception.userError(): EngineError = when (this) {
    is CancellationException -> throw this
    is EngineException -> error
    else -> EngineError.UNKNOWN
}
