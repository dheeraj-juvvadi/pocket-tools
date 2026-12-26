package dev.dheeraj.pocket.scan

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal data class ScanWork(val label: String, val index: Int = 0, val count: Int = 0, val cancellable: Boolean = true)

internal class ScannerModel(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    var session by mutableStateOf(state.get<String>("session"))
        private set
    private var files: ScanStorage? = session?.let { ScanStorage(application, it) }
    val storage get() = checkNotNull(files)
    private val bookState = mutableStateOf(state.get<ScanBook>("book") ?: ScanBook())
    var book: ScanBook
        get() = bookState.value
        private set(value) {
            bookState.value = value
            state["book"] = value
        }
    private val optionsState = mutableStateOf(state.get<PdfOptions>("options") ?: defaultOptions())
    var options: PdfOptions
        get() = optionsState.value
        private set(value) {
            optionsState.value = value
            state["options"] = value
        }
    private val preparedState = mutableStateOf(state.get<PreparedScan>("prepared"))
    var prepared: PreparedScan?
        get() = preparedState.value
        private set(value) {
            preparedState.value = value
            state["prepared"] = value
        }
    private val savedState = mutableStateOf(state.get<ExportedScan>("saved"))
    var saved: ExportedScan?
        get() = savedState.value
        private set(value) {
            savedState.value = value
            state["saved"] = value
        }
    var work by mutableStateOf<ScanWork?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var recognized by mutableStateOf<String?>(null)
    var feedback by mutableStateOf<String?>(null)
    var canUndo by mutableStateOf(false)
        private set
    private val history = ArrayDeque<ScanBook>()
    private var job: Job? = null

    fun open(id: String, incoming: List<Uri>) {
        if (session == id) return
        close()
        session = id
        state["session"] = id
        val store = ScanStorage(getApplication(), id)
        files = store
        viewModelScope.launch(Dispatchers.IO) { store.expireOldWork() }
        if (incoming.isNotEmpty()) importImages(incoming, InputSource.Picker)
    }

    fun close() {
        job?.cancel()
        job = null
        work = null
        files?.let { old -> viewModelScope.launch(Dispatchers.IO) { old.delete() } }
        files = null
        session = null
        state["session"] = null
        book = ScanBook()
        options = defaultOptions()
        prepared = null
        saved = null
        message = null
        recognized = null
        feedback = null
        history.clear()
        canUndo = false
    }

    override fun onCleared() {
        files?.delete()
    }

    private fun apply(result: ScanBook) {
        if (result == book) return
        if (book.pages.isNotEmpty()) {
            history.addLast(book)
            if (history.size > 24) history.removeFirst()
            canUndo = true
        }
        book = result
    }

    fun undo() {
        book = history.removeLastOrNull() ?: return
        canUndo = history.isNotEmpty()
    }

    fun select(index: Int) {
        if (index in book.pages.indices && index != book.selected) book = book.copy(selected = index)
    }

    fun change(page: ScanPage) = apply(book.update(page))
    fun move(from: Int, to: Int) = apply(book.move(from, to))
    fun duplicate() = apply(book.duplicateCurrent())
    fun remove() = apply(book.removeCurrent())

    fun setFinish(finish: Finish, all: Boolean) {
        val current = book.current ?: return
        if (all) apply(book.copy(pages = book.pages.map { it.copy(finish = finish) }))
        else change(current.copy(finish = finish))
    }

    fun cancel() {
        if (work?.cancellable == true) job?.cancel()
    }

    private fun run(initial: ScanWork, failure: String, task: suspend (ScanStorage) -> Unit) {
        if (work != null) return
        val sessionId = session ?: return
        val store = storage
        job = viewModelScope.launch {
            work = initial
            try {
                task(store)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ScanFailure) {
                if (session == sessionId) message = error.explanation
            } catch (_: OutOfMemoryError) {
                if (session == sessionId) message = "This page needs more memory. Try a smaller image or a compact PDF."
            } catch (_: Exception) {
                if (session == sessionId) message = failure
            } finally {
                if (session == sessionId) work = null
            }
        }
    }

    fun capture(jpeg: ByteArray) {
        if (book.remaining == 0) return
        run(ScanWork("Adding page"), "Couldn’t add this page. Try taking another photo.") { store ->
            val page = store.capture(jpeg)
            if (files === store) apply(book.append(listOf(page)))
        }
    }

    fun importImages(uris: List<Uri>, source: InputSource) {
        if (uris.isEmpty()) return
        val count = minOf(uris.size, book.remaining)
        if (count == 0) {
            message = "A PDF can contain up to $MAX_SCAN_PAGES pages. Save this scan to start another."
            return
        }
        run(ScanWork("Adding pages", 1, count), "Couldn’t add these photos. Try choosing them again.") { store ->
            val pages = mutableListOf<ScanPage>()
            var detail: String? = null
            try {
                for ((index, uri) in uris.take(count).withIndex()) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    work = ScanWork("Adding pages", index + 1, count)
                    try {
                        pages += store.import(uri, source)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (problem: ScanFailure) {
                        detail = problem.explanation
                    } catch (_: Exception) {
                        detail = "Choose a readable photo from this phone."
                    }
                }
            } finally {
                // Keep completed pages on a user cancellation without touching a new session.
                if (files === store && pages.isNotEmpty()) apply(book.append(pages))
            }
            val missing = uris.size - pages.size
            message = when {
                missing == 0 -> null
                pages.isEmpty() -> detail ?: "Couldn’t open the selected photos."
                count < uris.size -> "Added ${pages.size} pages. Each scan can hold up to $MAX_SCAN_PAGES."
                else -> "${pages.size} of ${uris.size} photos added. ${detail.orEmpty()}"
            }
        }
    }

    /** Detect each page independently. Commit all changes together, so one undo restores
     * the entire batch and cancelling never leaves a half-adjusted document. */
    fun detectPages() {
        val snapshot = book
        val pending = snapshot.pages.filter { it.crop == Crop.Full }
        if (pending.isEmpty()) return
        val label = "Finding edges"
        run(ScanWork(label, 1, pending.size), "Couldn’t check every page. No crops were changed.") { store ->
            val results = mutableMapOf<String, Crop>()
            for ((i, page) in pending.withIndex()) {
                work = ScanWork(label, i + 1, pending.size)
                val crop = withContext(Dispatchers.Default) {
                    val thumb = store.render(page.copy(finish = Finish.Original), 320)
                    try {
                        thumb.findDocument(strict = true)
                    } finally {
                        thumb.recycle()
                    }
                }
                if (crop != null) results[page.key] = crop
            }
            if (results.isEmpty()) {
                message = "No clear borders found. Use Crop to adjust a page by hand."
            } else {
                val changes = snapshot.pages.map { page ->
                    results[page.key]?.let { page.copy(crop = it) } ?: page
                }
                val selected = if (snapshot.current?.key in results) snapshot.selected
                    else changes.indexOfFirst { it.key in results }
                apply(ScanBook(changes, selected))
                feedback = if (results.size == 1) "Cropped 1 page" else "Cropped ${results.size} pages"
            }
        }
    }

    fun readText(page: ScanPage) {
        run(ScanWork("Reading text"), "Couldn’t read this page. Try a clearer photo.") {
            recognized = it.read(page)
        }
    }

    fun prepare(settings: PdfOptions) {
        val snapshot = book
        if (snapshot.pages.isEmpty()) return
        options = settings.copy(name = cleanFilename(settings.name))
        val label = if (options.searchable) "Reading pages" else "Creating PDF"
        run(ScanWork(label, 1, snapshot.pages.size), "Couldn’t create the PDF. Check available space and try again.") { store ->
            prepared = store.prepare(snapshot, options) { index ->
                withContext(Dispatchers.Main.immediate) { work = ScanWork(label, index, snapshot.pages.size) }
            }
        }
    }

    fun save(uri: Uri?) {
        val ready = prepared ?: return
        if (uri == null) {
            prepared = null
            val store = storage
            viewModelScope.launch(Dispatchers.IO) { store.discardPdf() }
            return
        }
        run(ScanWork("Saving PDF", cancellable = false), "Couldn’t save the PDF. Try a different folder.") { store ->
            prepared = null
            try {
                saved = store.save(uri, ready)
            } finally {
                withContext(Dispatchers.IO) { store.discardPdf() }
            }
        }
    }

    private companion object {
        fun defaultOptions(): PdfOptions {
            val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd MMM yyyy HH.mm"))
            return PdfOptions("Scan $date.pdf", searchable = dev.dheeraj.pocket.BuildConfig.FLAVOR == "full")
        }

        fun cleanFilename(raw: String): String {
            val base = raw.trim().replace(Regex("(?i)\\.pdf$"), "")
                .replace(Regex("""[\\/:*?"<>|\p{Cc}]"""), " ").trim(' ', '.').take(100)
            return if (base.isEmpty()) defaultOptions().name else "$base.pdf"
        }
    }
}
