package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.TransferProgress.Stage
import dev.dheeraj.pocket.storage.SpaceBudget
import dev.dheeraj.pocket.storage.SpaceFull
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs downloads a few at a time and keeps their history. Safe to call from any thread. */
internal class DownloadQueue(
    private val scope: CoroutineScope,
    private val store: HistoryStore,
    private val extractor: Extractor,
    private val transfer: Transfer,
    private val shelf: Shelf,
    private val network: Network,
    private val root: File,
    private val parallel: Int = 2,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val onEnd: (DownloadRecord) -> Unit = {},
    private val space: SpaceBudget? = null,
) {
    private class Entry(var record: DownloadRecord, val request: DownloadRequest, var quality: Quality? = null) {
        var job: Job? = null

        /** Grows with every cancel and retry, so a run that lost the race can't touch the record. */
        var run = 0
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val state = MutableStateFlow<List<DownloadRecord>>(emptyList())
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    private val cleaning = ConcurrentHashMap<String, Job>()
    private val loading: Job

    /** Newest first. */
    val downloads: StateFlow<List<DownloadRecord>> = state.asStateFlow()

    init {
        loading = scope.launch(Dispatchers.IO) { load() }
        scope.launch(Dispatchers.IO) {
            loading.join()
            for (signal in dirty) save()
        }
    }

    suspend fun awaitHistory() = loading.join()

    fun enqueue(item: MediaItem, quality: Quality): String = synchronized(lock) {
        val request = DownloadRequest(item.url, item.id, item.playlistIndex, quality.id, quality.kind, quality.height)
        entries.values.firstOrNull { it.record.state.isActive && it.request == request }?.let { return it.record.id }
        val record = DownloadRecord(
            id = UUID.randomUUID().toString(), title = item.title, source = item.source, pageUrl = item.url,
            thumbnail = item.thumbnail, kind = quality.kind, qualityLabel = quality.label,
            fileExtension = quality.fileExtension, state = DownloadState.QUEUED, createdAt = clock(),
        )
        entries[record.id] = Entry(record, request, quality)
        changed()
        startNext()
        record.id
    }

    fun cancel(id: String): Unit = synchronized(lock) {
        val entry = entries[id]?.takeIf { it.record.state.isActive } ?: return
        entry.run++
        entry.record = entry.record.copy(state = DownloadState.CANCELLED, progress = null, finishedAt = clock())
        entry.job?.cancel() ?: discard(id)
        changed()
    }

    fun cancelAll() = synchronized(lock) { entries.keys.toList().forEach(::cancel) }

    fun retry(id: String): Unit = synchronized(lock) {
        val entry = entries[id]?.takeIf { it.record.state == DownloadState.FAILED || it.record.state == DownloadState.CANCELLED } ?: return
        entry.run++
        // Media links expire, so anything found on a page is looked up again. The page link itself stays valid.
        if (entry.quality?.plan !is Plan.Site) entry.quality = null
        entry.record = entry.record.copy(state = DownloadState.QUEUED, error = null, progress = null, finishedAt = null)
        changed()
        startNext()
    }

    fun remove(id: String): Unit = synchronized(lock) {
        val entry = entries.remove(id) ?: return
        entry.run++
        entry.job?.cancel() ?: discard(id)
        changed()
    }

    fun clearFinished() = synchronized(lock) {
        entries.values.filter { !it.record.state.isActive }.map { it.record.id }.forEach(::remove)
    }

    /** Stops everything but keeps the partial data, so retry continues from it. */
    fun interrupt() = synchronized(lock) {
        for (entry in entries.values.filter { it.record.state.isActive }) {
            entry.run++
            entry.record = entry.record.interrupted()
            entry.job?.cancel()
        }
        changed()
    }

    private fun DownloadRecord.interrupted() =
        copy(state = DownloadState.FAILED, error = EngineError.INTERRUPTED, progress = null, finishedAt = clock())

    private fun load() {
        val stored = store.load()
        val folders = root.listFiles().orEmpty()
        synchronized(lock) {
            for ((record, request) in stored) {
                if (record.id in entries) continue
                entries[record.id] = Entry(if (record.state.isActive) record.interrupted() else record, request)
            }
            publish()
        }
        val old = clock() - KEEP_PARTIAL_MS
        val wanted = synchronized(lock) {
            entries.values.filter { it.record.state.isActive || it.record.state == DownloadState.FAILED && (it.record.finishedAt ?: 0) > old }
                .map { it.record.id }.toSet()
        }
        folders.filter { it.name !in wanted }.forEach { it.deleteRecursively() }
    }

    private fun save() {
        val snapshot = synchronized(lock) { entries.values.sortedByDescending { it.record.createdAt }.map { StoredDownload(it.record, it.request) } }
        try {
            store.save(snapshot)
        } catch (_: IOException) {
            // A full disk must not stop running downloads. The next change tries again.
        }
    }

    /** Call with the lock held after changing anything worth remembering. */
    private fun changed() {
        val extra = entries.values.filter { !it.record.state.isActive }.sortedByDescending { it.record.createdAt }.drop(MAX_HISTORY)
        extra.forEach { entries.remove(it.record.id) }
        publish()
        dirty.trySend(Unit)
    }

    private fun publish() {
        state.value = entries.values.map { it.record }.sortedByDescending { it.createdAt }
    }

    private fun startNext() {
        val waiting = entries.values.filter { it.record.state == DownloadState.QUEUED && it.job == null }.sortedBy { it.record.createdAt }
        val free = parallel - entries.values.count { it.job != null }
        for (entry in waiting.take(maxOf(0, free))) {
            val run = entry.run
            entry.job = scope.launch {
                try {
                    work(entry, run)
                } finally {
                    ended(entry)
                }
            }
        }
    }

    private fun ended(entry: Entry) = synchronized(lock) {
        entry.job = null
        val id = entry.record.id
        if (entries[id] !== entry || entry.record.state == DownloadState.CANCELLED || entry.record.state == DownloadState.COMPLETED) discard(id)
        startNext()
    }

    /** Deletes partial data in the background. A retry waits for this before it writes to the same folder. */
    private fun discard(id: String) {
        val job = scope.launch(Dispatchers.IO, CoroutineStart.LAZY) {
            File(root, id).deleteRecursively()
            cleaning.remove(id)
        }
        cleaning[id] = job
        job.start()
    }

    /** Applies [change] unless the download was cancelled, retried or removed since [run] started. */
    private fun update(entry: Entry, run: Int, save: Boolean = true, change: (DownloadRecord) -> DownloadRecord): DownloadRecord? = synchronized(lock) {
        if (entry.run != run || entries[entry.record.id] !== entry) return null
        val updated = change(entry.record)
        entry.record = updated
        if (save) changed() else publish()
        // An observer can retry as soon as we publish. Notify with this run's snapshot.
        updated
    }

    private suspend fun work(entry: Entry, run: Int) {
        val folder = File(root, entry.record.id)
        cleaning[entry.record.id]?.join()
        val budget = space ?: return transferToShelf(entry, run, folder)
        val lease = budget.open(folder)
        lease.use { withContext(it) { transferToShelf(entry, run, folder) } }
        // A native downloader can overshoot between two samples. Reclaim any excess
        // only after the writer has stopped and released the directory.
        if (entry.record.error == EngineError.NO_SPACE) budget.collect()
    }

    private suspend fun transferToShelf(entry: Entry, run: Int, folder: File) {
        var lookedUpAgain = false
        var drops = 0
        while (true) {
            if (!network.isOnline) {
                update(entry, run) { it.copy(state = DownloadState.WAITING_FOR_NETWORK, progress = null) }
                network.awaitOnline()
            }
            update(entry, run) { it.copy(state = DownloadState.RUNNING, progress = TransferProgress(Stage.PREPARING)) }
            try {
                val quality = entry.quality ?: locate(entry.request).also { entry.quality = it }
                val file = transfer.run(quality, folder) { progress -> update(entry, run, save = false) { it.copy(progress = progress) } }
                val saved = shelf.save(file, FileNames.clean(entry.record.title), file.extension)
                if (!complete(entry, run, quality, saved)) shelf.discard(saved)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: SpaceFull) {
                fail(entry, run, EngineError.NO_SPACE)
                return
            } catch (e: EngineException) {
                val dropped = !network.isOnline || e.error == EngineError.OFFLINE
                if (dropped && drops++ < MAX_DROPS) {
                    pause(DROP_PAUSE_MS)
                    continue
                }
                // Signed media links expire while waiting in the queue, so a refusal earns one fresh lookup.
                if (e.error in STALE && !lookedUpAgain) {
                    lookedUpAgain = true
                    entry.quality = null
                    continue
                }
                fail(entry, run, e.error)
                return
            } catch (_: Exception) {
                fail(entry, run, EngineError.UNKNOWN)
                return
            }
        }
    }

    private fun complete(entry: Entry, run: Int, quality: Quality, saved: Shelf.Saved): Boolean {
        val plan = quality.plan
        val done = update(entry, run) {
            it.copy(
                state = DownloadState.COMPLETED, progress = null, finishedAt = clock(), fileName = saved.name,
                contentUri = saved.uri, bytes = saved.bytes, fileExtension = saved.name.substringAfterLast('.', it.fileExtension),
                // A direct media link can carry an access token, and a finished download no longer needs it.
                pageUrl = if (plan is Plan.File && plan.url == it.pageUrl) Links.withoutQuery(it.pageUrl) else it.pageUrl,
            )
        } ?: return false
        onEnd(done)
        return true
    }

    private fun fail(entry: Entry, run: Int, error: EngineError) {
        val done = update(entry, run) {
            it.copy(state = DownloadState.FAILED, error = error, progress = null, finishedAt = clock())
        } ?: return
        onEnd(done)
    }

    /** Finds the same item again and picks the same quality, or the closest one still offered. */
    private suspend fun locate(request: DownloadRequest): Quality = withContext(Dispatchers.Default) {
        val found = extractor.inspect(request.page).items
        val item = found.firstOrNull { it.id == request.itemId }
            ?: found.firstOrNull { request.index != null && it.playlistIndex == request.index }
            ?: found.singleOrNull()
            ?: throw EngineException(EngineError.NOT_FOUND)
        val choices = extractor.resolve(item).qualities
        choices.firstOrNull { it.id == request.qualityId }
            ?: choices.filter { it.kind == request.kind }.minByOrNull { abs((it.height ?: 0) - (request.height ?: 0)) }
            ?: throw EngineException(EngineError.NOT_FOUND)
    }

    private companion object {
        const val MAX_HISTORY = 200
        const val MAX_DROPS = 20
        const val DROP_PAUSE_MS = 2_000L
        const val KEEP_PARTIAL_MS = 7L * 24 * 60 * 60 * 1000
        val STALE = setOf(EngineError.REFUSED, EngineError.NOT_FOUND)
    }
}
