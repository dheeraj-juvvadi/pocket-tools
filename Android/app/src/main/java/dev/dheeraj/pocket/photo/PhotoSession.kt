package dev.dheeraj.pocket.photo

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Holds a single editing session across rotation. No full-resolution image lives in this state. */
internal class PhotoSession(app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private val cache = app.cacheDir
    private val storage = app.getSharedPreferences("photo-grades", 0)

    var started = false
    var supplied: Uri? = null
    var source by mutableStateOf<PhotoSource?>(null)
        private set
    var preview by mutableStateOf<PhotoPreview?>(null)
        private set
    var thumbnails by mutableStateOf<Map<Look, Bitmap>>(emptyMap())
        private set
    var tool by mutableStateOf(PhotoTool.Light)
        private set
    var recipe by mutableStateOf(PhotoRecipe())
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set
    var before by mutableStateOf(false)
    var focused by mutableStateOf(false)
        private set
    var showHistogram by mutableStateOf(storage.getBoolean("histogram", true))
        private set
    var loading by mutableStateOf(false)
        private set
    var progress by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var result by mutableStateOf<PhotoCopy?>(null)
    var options by mutableStateOf(ExportOptions())
    var presets by mutableStateOf(readPresets(storage.getString("presets", null)))
        private set

    private var savedRecipe by mutableStateOf(PhotoRecipe())
    private var history = EditHistory(PhotoRecipe())
    private var openJob: Job? = null
    private var thumbJob: Job? = null
    private var renderJob: Job? = null
    private var queued: PreviewRequest? = null
    private var requested: PreviewRequest? = null
    private var thumbnailGrade: Grade? = null
    private var notified: PhotoCopy? = null
    val dirty get() = recipe != savedRecipe && recipe != PhotoRecipe()
    val outputSize get() = source?.size?.let { recipe.frame.dimensions(it) }
    val busy get() = loading || progress != null

    private data class PreviewRequest(val image: PhotoSource, val edit: PhotoRecipe, val draft: Boolean)

    fun open(uri: Uri) {
        if (busy) return
        loading = true
        error = null
        openJob = viewModelScope.launch {
            try {
                val input = withContext(Dispatchers.IO) { PhotoFiles.open(resolver, uri) }
                clearPreview()
                source = input
                preview = PhotoPreview(input.preview, input.preview, input.baseline)
                recipe = PhotoRecipe()
                savedRecipe = recipe
                history = EditHistory(recipe)
                canUndo = false
                canRedo = false
                before = false
                focused = false
                tool = PhotoTool.Light
                result = null
                options = options.copy(longest = Int.MAX_VALUE)
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                error = "This photo needs more memory. Try a smaller image."
            } catch (_: SecurityException) {
                error = "Access expired. Choose the photo again."
            } catch (_: Exception) {
                error = "Couldn’t open this photo. Choose a JPEG, PNG, WebP or HEIC file."
            } finally {
                loading = false
            }
        }
    }

    fun select(next: PhotoTool) {
        if (tool == next || busy) return
        val cropChanged = tool == PhotoTool.Crop || next == PhotoTool.Crop
        tool = next
        before = false
        if (cropChanged) requestPreview(false)
        if (next == PhotoTool.Looks) requestThumbnails()
    }

    fun setFocus(enabled: Boolean) {
        if (busy || enabled == focused) return
        focused = enabled
        before = false
        if (tool == PhotoTool.Crop) requestPreview(false)
    }

    fun change(next: PhotoRecipe, draft: Boolean = false) {
        if (busy) return
        if (draft) history.preview(next) else history.commit(next)
        sync(draft)
    }

    fun commit() = change(recipe)
    fun grade(next: Grade, draft: Boolean = false) = change(recipe.copy(grade = next), draft)
    fun frame(next: Frame, draft: Boolean = false) = change(recipe.copy(frame = next), draft)
    fun undo() { history.undo(); sync(false) }
    fun redo() { history.redo(); sync(false) }

    private fun sync(draft: Boolean) {
        recipe = history.current
        canUndo = history.canUndo
        canRedo = history.canRedo
        before = false
        requestPreview(draft)
        if (!draft && tool == PhotoTool.Looks) requestThumbnails()
    }

    private fun requestPreview(draft: Boolean) {
        val image = source ?: return
        val crop = tool == PhotoTool.Crop && !focused
        // During crop drags only the overlay changes. Re-render on angle, mirror or rotation.
        val edit = if (crop) recipe.copy(frame = recipe.frame.copy(cut = Cut(), aspect = Aspect.Free)) else recipe
        val key = PreviewRequest(image, edit, draft && (!crop || edit.frame.angle != requested?.edit?.frame?.angle))
        if (requested == key || (crop && draft && requested?.edit == edit)) return
        requested = key
        queued = key
        if (renderJob?.isActive == true) return
        // A single writer with a one-frame mailbox limits allocations and avoids starving slow phones.
        renderJob = viewModelScope.launch {
            while (true) {
                val next = queued ?: break
                queued = null
                try {
                    val update = withContext(Dispatchers.Default) {
                        PhotoFiles.preview(next.image, next.edit, next.draft)
                    }
                    if (source === next.image && (next == requested || requested?.draft == true)) preview = update
                } catch (e: CancellationException) {
                    throw e
                } catch (_: OutOfMemoryError) {
                    if (!next.draft) queued = next.copy(draft = true).also { requested = it }
                    else error = "Memory is low. Try closing another app."
                } catch (_: Exception) {
                    error = "Couldn’t preview that edit. Try undoing it."
                }
            }
        }
    }

    private fun requestThumbnails() {
        val image = source ?: return
        val base = recipe.grade.withLook(Look.None)
        if (thumbnailGrade == base) return
        thumbnailGrade = base
        thumbJob?.cancel()
        thumbJob = viewModelScope.launch {
            try {
                thumbnails = withContext(Dispatchers.Default) { PhotoFiles.thumbnails(image, base) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                thumbnails = emptyMap()
            } catch (_: Exception) {
                thumbnails = emptyMap()
            }
        }
    }

    fun toggleHistogram() {
        showHistogram = !showHistogram
        storage.edit().putBoolean("histogram", showHistogram).apply()
    }

    fun savePreset(name: String) {
        val title = name.trim().take(32)
        if (title.isEmpty()) return
        presets = listOf(PhotoPreset(title, recipe.grade)) + presets.filterNot { it.name.equals(title, true) }
        storage.edit().putString("presets", encodePresets(presets)).apply()
    }

    fun removePreset(item: PhotoPreset) {
        presets = presets - item
        storage.edit().putString("presets", encodePresets(presets)).apply()
    }

    fun export(destination: Uri) {
        if (busy) return
        val image = source ?: return
        val edit = recipe
        val output = options
        progress = 0f
        notified = null
        viewModelScope.launch {
            try {
                result = withContext(Dispatchers.IO) {
                    PhotoFiles.export(resolver, cache, image, edit, output, destination) { progress = it }
                }
                savedRecipe = edit
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                error = "Memory is low. Export a smaller copy."
            } catch (_: SecurityException) {
                error = "Access expired. Choose the file or save location again."
            } catch (e: IOException) {
                error = when {
                    e.message == "Choose a different file to keep the original." -> e.message
                    e.message == "This photo needs a smaller export size." -> e.message
                    e.message == "The original changed. Open it again." -> e.message
                    else -> "Couldn’t save the copy. Check free space and choose another location."
                }
            } catch (_: Exception) {
                error = "Couldn’t save this copy. Try a smaller size or a new location."
            } finally {
                progress = null
            }
        }
    }

    fun deliverResult(onSaved: (Uri, String) -> Unit) {
        result?.let { copy ->
            if (notified !== copy) {
                notified = copy
                onSaved(copy.uri, copy.name)
            }
        }
    }

    private fun clearPreview() {
        renderJob?.cancel()
        thumbJob?.cancel()
        queued = null
        requested = null
        thumbnailGrade = null
        thumbnails = emptyMap()
        preview = null
    }

    fun close() {
        openJob?.cancel()
        focused = false
        before = false
        clearPreview()
        source = null
        supplied = null
        started = false
        result = null
        notified = null
        error = null
        history = EditHistory(PhotoRecipe())
        recipe = history.current
        savedRecipe = recipe
    }
}
