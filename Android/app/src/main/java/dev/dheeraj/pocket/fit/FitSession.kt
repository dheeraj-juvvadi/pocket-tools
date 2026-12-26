package dev.dheeraj.pocket.fit

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SavedFit(val uri: Uri, val name: String)

internal class FitSession(app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private val gate = Mutex()
    private var task: Job? = null
    private var pending: FitOutput? = null
    private var started = false
    private var initialUri: Uri? = null

    var input by mutableStateOf<FitInput?>(null)
        private set
    var output by mutableStateOf<FitOutput?>(null)
        private set
    var draft by mutableStateOf(FitDraft())
        private set
    var loading by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(false)
        private set
    var writing by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
    var saved by mutableStateOf<SavedFit?>(null)
    var shared by mutableStateOf<Uri?>(null)
    val ready get() = output != null && !loading && !writing && !preparing

    fun start(uri: Uri?, choose: () -> Unit) {
        if (started && initialUri == uri) return
        started = true
        initialUri = uri
        if (uri == null) choose() else open(uri)
    }

    fun open(uri: Uri) {
        if (loading || writing) return
        task?.cancel()
        preparing = false
        loading = true
        notice = null
        problem = null
        viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) { gate.withLock { FitEngine.open(resolver, uri) } }
                input = source
                output = null
                saved = null
                draft = draft.copy(x = .5f, y = .5f)
                loading = false
                refresh(immediate = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                openFailed("This photo needs more memory. Try a smaller one.")
            } catch (_: SecurityException) {
                openFailed("Android can’t read that photo. Choose it again.")
            } catch (_: Exception) {
                openFailed("Couldn’t open that photo. Try a JPEG, PNG or WebP file.")
            }
        }
    }

    private fun openFailed(reason: String) {
        loading = false
        if (input == null) problem = reason else {
            notice = reason
            if (output == null) refresh(immediate = true)
        }
    }

    fun update(next: FitDraft, immediate: Boolean = false) {
        if (draft == next || writing || loading) return
        draft = next
        refresh(immediate)
    }

    fun usePixels(enabled: Boolean) {
        val base = output?.encoded?.size ?: input?.photo?.size?.limited(1200) ?: return
        update(draft.copy(exact = enabled, width = draft.width.ifBlank { base.w.toString() },
            height = draft.height.ifBlank { base.h.toString() }), immediate = true)
    }

    fun moveCrop(dx: Float, dy: Float, dragging: Boolean) {
        if (writing || loading || draft.spec()?.crop != true) return
        val next = draft.copy(x = (draft.x + dx).coerceIn(0f, 1f), y = (draft.y + dy).coerceIn(0f, 1f))
        if (next == draft) return
        draft = next
        if (dragging) {
            task?.cancel()
            output = null
            problem = null
            preparing = true
        } else refresh(immediate = true)
    }

    fun finishDrag() {
        if (preparing && output == null) refresh(immediate = true)
    }

    fun refresh(immediate: Boolean = false) {
        val source = input ?: return
        task?.cancel()
        output = null
        problem = null
        preparing = false
        val request = draft.spec() ?: return
        preparing = true
        task = viewModelScope.launch {
            if (!immediate) delay(230)
            try {
                val result = withContext(Dispatchers.Default) {
                    gate.withLock { FitEngine.prepare(resolver, source, request) }
                }
                if (request == draft.spec() && source === input) output = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: FitLimit) {
                problem = e.message
            } catch (_: OutOfMemoryError) {
                problem = "Memory is low. Try fewer pixels or a smaller limit."
            } catch (_: Exception) {
                problem = "Couldn’t prepare this JPEG. Try a different size or open the photo again."
            }
            preparing = false
        }
    }

    /** Pin the exact result the user saw while the system save picker is open. */
    fun startSave(): String? {
        if (!ready) return null
        pending = output
        return pending?.filename
    }

    fun finishSave(uri: Uri?) {
        val selected = pending
        pending = null
        if (uri == null) return
        val source = input
        if (source == null || selected == null || selected !== output) {
            notice = "Choose the photo again to save a fresh copy."
            return
        }
        writing = true
        viewModelScope.launch {
            try {
                val name = withContext(Dispatchers.IO) { FitEngine.save(resolver, source, selected, uri) }
                saved = SavedFit(uri, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FitLimit) {
                notice = e.message
            } catch (_: Exception) {
                notice = "The copy couldn’t be saved. Try a different location."
            } finally {
                writing = false
            }
        }
    }

    fun share() {
        if (!ready) return
        val selected = output ?: return
        writing = true
        viewModelScope.launch {
            try {
                shared = withContext(Dispatchers.IO) { FitEngine.share(getApplication(), selected) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "Can’t share this copy. Save it to Files instead."
            } finally {
                writing = false
            }
        }
    }
}
