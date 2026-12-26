package dev.dheeraj.pocket.extras

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

/** A picked file, copied into private storage so slow or revoked sources can't interrupt the work. */
internal class ImportedFile(val file: File, val name: String) {
    val size: Long = file.length()
}

internal class OutputFile(val file: File, val name: String, val mime: String, val detail: String = "", val page: Int = 0, val exactSize: Boolean = false) {
    val size: Long = file.length()
}

internal class Output(
    val files: List<OutputFile>,
    /** Size of the originals, when shrinking them was the point. */
    val before: Long? = null,
    val note: String? = null,
)

internal sealed interface Work {
    data object Idle : Work
    data class Running(val label: String, val done: Int = 0, val total: Int = 0) : Work
    class Finished(val output: Output, val saved: String? = null, val uri: Uri? = null) : Work
}

internal class PasswordRequest(val fileName: String, val reason: PdfLockedException.Reason) {
    val answer = CompletableDeferred<String?>()
}

/** Reports progress and stops the block when the person cancels. */
internal class Ticker(private val scope: CoroutineScope, private val session: ExtraSession, private val label: String) : Steps {
    private var last = 0L

    fun check() = scope.ensureActive()

    override fun step(done: Int, total: Int) {
        check()
        val now = SystemClock.uptimeMillis()
        if (now - last < 60 && done != total) return
        last = now
        session.report(Work.Running(label, done, total))
    }

    /** The same ticker for one part of a longer job. */
    fun part(index: Int, count: Int) = Steps { done, total ->
        step(index * PART + if (total > 0) (done.toLong() * PART / total).toInt() else 0, count * PART)
    }

    private companion object {
        const val PART = 1000
    }
}

private class Workspace(app: Application, val id: String = UUID.randomUUID().toString()) {
    init { require(UUID.fromString(id).toString() == id) }
    val receipt = File(app.cacheDir, "extras/pending/$id")
    var inPicker = false
    val input = File(app.cacheDir, "extras/in/$id")
    val output = File(ExtraShareProvider.outputRoot(app), id)
    var shared = false

    /** Shared files stay until the daily sweep, because the other app may still be reading them. */
    fun clear() {
        input.deleteRecursively()
        if (!inPicker) {
            receipt.delete()
            if (!shared) output.deleteRecursively()
        }
    }
}

/** Holds one tool's files, choices and running job across rotation. */
internal class ExtraSession(app: Application) : AndroidViewModel(app) {
    private var inputHandled = false
    private var incoming: List<Uri> = emptyList()

    fun supply(uris: List<Uri>) {
        if (!inputHandled) incoming = uris
    }

    fun consume(many: Boolean, accept: (List<Uri>) -> Unit) {
        if (inputHandled || incoming.isEmpty()) return
        inputHandled = true
        val items = incoming
        incoming = emptyList()
        accept(if (many) items else items.take(1))
    }
    var work: Work by mutableStateOf(Work.Idle)
        private set
    var problem: String? by mutableStateOf(null)
    var passwordRequest: PasswordRequest? by mutableStateOf(null)
        private set

    /** Replaced on [reset], so clearing up one visit can never delete files from the next. */
    private var workspace = Workspace(app)
    private var job: Job? = null
    private var counter = 0
    private var held: Any? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { sweep(app) }
    }

    /** The tool's own state. Created once and closed with the session. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> state(create: () -> T): T = (held as T?) ?: create().also { held = it }

    fun report(running: Work.Running) {
        if (work is Work.Running) work = running
    }

    /** Runs a job that ends with files to save. */
    fun produce(label: String, block: suspend Ticker.(folder: File) -> Output) = start(label) {
        val folder = File(workspace.output, "${counter++}").apply { mkdirs() }
        var finished = false
        try {
            val output = it.block(folder)
            it.check()
            finished = true
            Work.Finished(output)
        } finally {
            if (!finished) folder.deleteRecursively()
        }
    }

    /** Runs a job that only changes the tool's state, such as reading picked files. */
    fun load(label: String, block: suspend Ticker.() -> Unit) = start(label) {
        it.block()
        Work.Idle
    }

    private fun start(label: String, block: suspend (Ticker) -> Work) {
        val previous = job
        previous?.cancel()
        problem = null
        val initial = Work.Running(label)
        work = initial
        lateinit var own: Job
        own = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // A cancelled encoder may still be finishing. Two at once could run out of memory.
            previous?.join()
            val next = try {
                withContext(Dispatchers.IO) { block(Ticker(this, this@ExtraSession, label)) }
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failure: Throwable) {
                if (job === own) problem = explain(failure)
                Work.Idle
            }
            if (job === own) work = next
        }
        job = own
        own.start()
    }

    fun cancel() {
        job?.cancel()
        passwordRequest?.answer?.complete(null)
        passwordRequest = null
        work = Work.Idle
    }

    /** Leaves the result and returns to the tool with its files and choices intact. */
    fun edit() {
        if (work is Work.Finished) work = Work.Idle
    }

    fun reset() {
        cancel()
        problem = null
        val closing = held
        held = null
        (closing as? Closeable)?.close()
        val last = job
        val old = workspace
        workspace = Workspace(getApplication())
        viewModelScope.launch(NonCancellable + Dispatchers.IO) {
            last?.join()
            old.clear()
        }
    }

    override fun onCleared() {
        (held as? Closeable)?.close()
        workspace.clear()
    }

    // Input

    fun newInputFile(extension: String): File {
        val folder = workspace.input.apply { mkdirs() }
        return File(folder, "${UUID.randomUUID()}.$extension")
    }

    suspend fun import(uri: Uri, ticker: Ticker): ImportedFile = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var expected = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                if (!it.isNull(0)) name = it.getString(0)
                if (!it.isNull(1)) expected = it.getLong(1)
            }
        }
        val target = newInputFile("bin")
        // The copy plus a result of similar size.
        if (expected > 0 && target.parentFile!!.usableSpace < expected * 2 + SPARE) throw ToolException(NO_SPACE)
        try {
            val input = resolver.openInputStream(uri) ?: throw FileNotFoundException()
            input.use { from ->
                target.outputStream().use { to ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = from.read(buffer)
                        if (count < 0) break
                        ticker.check()
                        to.write(buffer, 0, count)
                    }
                }
            }
            if (target.length() == 0L) throw ToolException("$name is empty.")
            ImportedFile(target, name)
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
    }

    /**
     * Imports a PDF and returns a copy that needs no password, asking for one when required.
     * Returns null when the person declines to enter it.
     */
    suspend fun importPdf(uri: Uri, ticker: Ticker): PdfSource? {
        val imported = import(uri, ticker)
        var password = ""
        while (true) {
            try {
                val (file, pages, wasLocked) = PdfFile(imported.file, password).use { pdf ->
                    if (!pdf.encrypted) Triple(imported.file, pdf.pages.size, false)
                    else {
                        val open = newInputFile("pdf")
                        PdfOps.rewrite(pdf, open, null, { _, _ -> ticker.check() })
                        Triple(open, pdf.pages.size, true)
                    }
                }
                if (wasLocked) imported.file.delete()
                return PdfSource(imported.name, file, imported.size, pages, wasLocked)
            } catch (locked: PdfLockedException) {
                password = ask(imported.name, locked.reason) ?: run {
                    imported.file.delete()
                    return null
                }
            } catch (failure: Throwable) {
                imported.file.delete()
                throw failure
            }
        }
    }

    private suspend fun ask(name: String, reason: PdfLockedException.Reason): String? {
        val request = PasswordRequest(name, reason)
        withContext(Dispatchers.Main) { passwordRequest = request }
        return try {
            request.answer.await()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { if (passwordRequest === request) passwordRequest = null }
        }
    }

    // Output

    /** Record metadata on the IO dispatcher. The result files already exist in this workspace. */
    suspend fun preparePicker(): String? {
        val current = work as? Work.Finished ?: return null
        val active = workspace
        if (active.inPicker) return null
        problem = null
        try {
            withContext(Dispatchers.IO) {
                OutputReceipt.write(active.receipt, active.output, current.output, active.shared)
            }
        } catch (stopped: CancellationException) {
            throw stopped
        } catch (failure: Exception) {
            if (work === current) problem = explain(failure)
            return null
        }
        if (work !== current || active !== workspace) return null
        active.inPicker = true
        return active.id
    }

    /** Prevent automatic reimport before Android delivers a result to a recreated activity. */
    fun expectPicker(id: String) {
        if (workspace.id != id) inputHandled = true
    }

    fun finishPicker(id: String, target: Uri?, tree: Boolean, onSaved: (Uri, String) -> Unit) {
        fun finish() {
            val active = workspace
            active.inPicker = false
            if (target == null) return
            if (tree) saveInto(target, onSaved) else saveTo(target, onSaved)
        }
        if (workspace.id == id) {
            if (workspace.inPicker) finish()
            return
        }
        if (work != Work.Idle) return
        inputHandled = true
        work = Work.Running("Checking copies")
        job = viewModelScope.launch {
            try {
                val restored = Workspace(getApplication(), id)
                val (output, shared) = withContext(Dispatchers.IO) {
                    OutputReceipt.read(restored.receipt, restored.output)
                }
                restored.shared = shared
                workspace = restored
                counter = output.files.maxOf { it.file.parentFile?.name?.toIntOrNull() ?: 0 } + 1
                work = Work.Finished(output)
                finish()
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (_: Exception) {
                work = Work.Idle
                problem = "Android cleared a prepared file. Choose the originals again."
                if (target != null && !tree) withContext(Dispatchers.IO) { discard(target) }
            }
        }
    }

    /** Writes the only result file to the document the person created. */
    fun saveTo(target: Uri, onSaved: (Uri, String) -> Unit) {
        val finished = work as? Work.Finished
        val source = finished?.output?.files?.singleOrNull()
        if (source == null) {
            // The app was restarted while the picker was open, so there is nothing left to write.
            discard(target)
            problem = "The result is no longer available. Please run the tool again."
            return
        }
        save(finished, onSaved) { ticker ->
            try {
                write(source, target, ticker, 0, 1)
            } catch (failure: Throwable) {
                discard(target)
                throw failure
            }
            val name = displayName(target) ?: source.name
            listOf(target to name) to "Saved as $name"
        }
    }

    /** Writes every result file into the folder the person picked. */
    fun saveInto(tree: Uri, onSaved: (Uri, String) -> Unit) {
        val finished = work as? Work.Finished ?: return
        val files = finished.output.files
        val resolver = getApplication<Application>().contentResolver
        save(finished, onSaved) { ticker ->
            val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val done = ArrayList<Pair<Uri, String>>()
            try {
                files.forEachIndexed { index, source ->
                    val target = DocumentsContract.createDocument(resolver, folder, source.mime, source.name)
                        ?: throw IOException("createDocument returned nothing")
                    try {
                        write(source, target, ticker, index, files.size)
                    } catch (failure: Throwable) {
                        discard(target)
                        throw failure
                    }
                    done += target to (displayName(target) ?: source.name)
                }
            } catch (failure: Exception) {
                if (done.isEmpty() || failure is CancellationException) {
                    done.forEach { discard(it.first) }
                    throw failure
                }
                problem = "Saved ${done.size} of ${files.size}. ${explain(failure)}"
            }
            val where = displayName(folder)
            done to "Saved ${done.size} files" + if (where != null) " to $where" else ""
        }
    }

    private fun save(
        finished: Work.Finished,
        onSaved: (Uri, String) -> Unit,
        block: suspend (Ticker) -> Pair<List<Pair<Uri, String>>, String>,
    ) {
        problem = null
        work = Work.Running("Saving")
        lateinit var own: Job
        own = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val (saved, message) = withContext(Dispatchers.IO) { block(Ticker(this, this@ExtraSession, "Saving")) }
                if (job === own) work = Work.Finished(finished.output, message, saved.singleOrNull()?.first)
                saved.forEach { (uri, name) -> onSaved(uri, name) }
            } catch (stopped: CancellationException) {
                if (job === own) work = finished
                throw stopped
            } catch (failure: Throwable) {
                if (job === own) {
                    problem = explain(failure)
                    work = finished
                }
            }
        }
        job = own
        own.start()
    }

    private fun write(source: OutputFile, target: Uri, ticker: Ticker, index: Int, count: Int) {
        val part = ticker.part(index, count)
        val out = getApplication<Application>().contentResolver.openOutputStream(target, "wt")
            ?: throw FileNotFoundException()
        out.use { to ->
            source.file.inputStream().use { from ->
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    val read = from.read(buffer)
                    if (read < 0) break
                    to.write(buffer, 0, read)
                    total += read
                    part.step((total * 1000 / source.size).toInt(), 1000)
                }
            }
        }
        if (source.exactSize) {
            val length = runCatching {
                getApplication<Application>().contentResolver.openFileDescriptor(target, "r")?.use { it.statSize }
            }.getOrNull()
            if (length != null && length >= 0 && length != source.size) {
                throw ToolException("The saved size changed. Choose a different folder or share the verified copies.")
            }
        }
    }

    private fun discard(target: Uri) {
        runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, target) }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        getApplication<Application>().contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** Links other apps can read, or null when the host has not declared the provider. */
    fun shareLinks(output: Output): List<Uri>? {
        val links = output.files.map { ExtraShareProvider.uriFor(getApplication(), it.file) ?: return null }
        workspace.shared = true
        return links
    }

    companion object {
        private const val SPARE = 8L * 1024 * 1024
        private const val NO_SPACE = "There isn't enough free storage. Free up some space and try again."

        fun explain(failure: Throwable): String {
            var cause: Throwable? = failure
            while (cause != null) {
                if (cause is ToolException) return cause.message!!
                if (cause is ErrnoException && cause.errno == OsConstants.ENOSPC) return NO_SPACE
                cause = cause.cause
            }
            return when (failure) {
                is OutOfMemoryError -> "This file is too large for the memory available. Try a smaller size."
                is SecurityException, is FileNotFoundException -> "Android no longer allows access to this file. Pick it again."
                is IOException -> "The file couldn't be read or written. Check your storage and try again."
                else -> "Something went wrong with this file. The original is unchanged."
            }
        }

        private fun sweep(context: Context) {
            val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            for (folder in listOf(File(context.cacheDir, "extras/in"), File(context.cacheDir, "extras/pending"),
                ExtraShareProvider.outputRoot(context))) {
                folder.listFiles()?.filter { it.lastModified() < old }?.forEach(File::deleteRecursively)
            }
        }
    }
}
