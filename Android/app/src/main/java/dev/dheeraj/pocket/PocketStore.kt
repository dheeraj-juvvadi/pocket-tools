package dev.dheeraj.pocket

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.dheeraj.pocket.download.engine.DownloadRecord
import dev.dheeraj.pocket.download.engine.DownloadState
import dev.dheeraj.pocket.ui.ToolArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.dheeraj.pocket.sync.SiftSync
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class Look { Dark, Light, System }

data class PocketFile(
    val uri: Uri,
    val name: String,
    val mime: String,
    val created: Long,
    val sourceId: String? = null,
) {
    val type: String get() = when {
        mime.startsWith("image/") -> "Photos"
        mime.startsWith("video/") -> "Videos"
        mime.startsWith("audio/") -> "Audio"
        else -> "Documents"
    }
}

fun List<DownloadRecord>.savedFiles(): List<PocketFile> = mapNotNull { row ->
    val raw = row.contentUri ?: return@mapNotNull null
    if (row.state != DownloadState.COMPLETED) return@mapNotNull null
    val name = row.fileName ?: row.title
    val kind = if (row.kind.name == "AUDIO") "audio" else "video"
    PocketFile(Uri.parse(raw), name, "$kind/*", row.finishedAt ?: row.createdAt, row.id)
}

fun inferMime(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    "jpg", "jpeg" -> "image/jpeg"
    "heic" -> "image/heic"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "svg" -> "image/svg+xml"
    "pdf" -> "application/pdf"
    "doc" -> "application/msword"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "mp4", "m4v" -> "video/mp4"
    "webm" -> "video/webm"
    "m4a", "aac" -> "audio/mp4"
    "wav" -> "audio/wav"
    "mp3" -> "audio/mpeg"
    "zip" -> "application/zip"
    "txt" -> "text/plain"
    else -> "application/octet-stream"
}

/** Small private index of files exported by the tools. The downloader owns its own queue. */
class PocketStore(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    val sound = PocketSound(application, preferences)
    var haptics by mutableStateOf(preferences.getBoolean("haptics", true))
        private set
    fun setTouchFeedback(value: Boolean) {
        haptics = value
        preferences.edit { putBoolean("haptics", value) }
    }

    var welcomed by mutableStateOf(preferences.getBoolean("welcomed", false))
        private set

    fun finishWelcome() {
        welcomed = true
        preferences.edit { putBoolean("welcomed", true) }
    }

    override fun onCleared() { sound.release() }

    var look by mutableStateOf(Look.entries.getOrElse(preferences.getInt("look", Look.System.ordinal)) { Look.System })
        private set
    var preferredHeight by mutableIntStateOf(preferences.getInt("height", 1080))
        private set
    var pinned by mutableStateOf(
        preferences.getString("pinned", null)?.split(',')?.filter(String::isNotBlank).orEmpty()
    )
        private set
    var files by mutableStateOf(readIndex(preferences.getString("files", "[]") ?: "[]"))
        private set

    internal val art = ToolArt(application.resources)
    internal val sync = SiftSync.get(application)
    internal val updates = dev.dheeraj.pocket.update.UpdateCenter(application,viewModelScope)
    var siftFiles by mutableStateOf<List<PocketFile>>(emptyList())
        private set

    init {
        viewModelScope.launch {
            sync.state.map { it.files }.distinctUntilChanged().collect { siftFiles = it }
        }
    }

    fun setTheme(value: Look) {
        look = value
        preferences.edit { putInt("look", value.ordinal) }
    }

    fun setResolution(value: Int) {
        preferredHeight = value
        preferences.edit { putInt("height", value) }
    }

    fun togglePin(id: String) {
        pinned = if (id in pinned) pinned - id else listOf(id) + pinned
        preferences.edit { putString("pinned", pinned.joinToString(",")) }
    }

    fun addFile(uri: Uri, name: String) {
        if (uri.scheme != "content") return
        val new = PocketFile(uri, name, inferMime(name), System.currentTimeMillis())
        files = (listOf(new) + files.filterNot { it.uri == uri }).take(80)
        writeIndex()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    }

    fun forget(uri: Uri) {
        if (siftFiles.any { it.uri == uri }) sync.removeHistory(uri)
        files = files.filterNot { it.uri == uri }
        writeIndex()
    }

    fun clearHistory() {
        if (siftFiles.isNotEmpty()) sync.removeHistory(null)
        files = emptyList()
        writeIndex()
    }

    private fun writeIndex() {
        val index = JSONArray()
        files.forEach { item ->
            index.put(JSONObject().put("uri", item.uri.toString()).put("name", item.name)
                .put("time", item.created))
        }
        preferences.edit { putString("files", index.toString()) }
    }

    private fun readIndex(raw: String): List<PocketFile> = runCatching {
        val items = JSONArray(raw)
        (0 until minOf(items.length(), 80)).mapNotNull { position ->
            val row = items.optJSONObject(position) ?: return@mapNotNull null
            val uri = Uri.parse(row.optString("uri"))
            if (uri.scheme != "content") return@mapNotNull null
            val name = row.optString("name").ifBlank { "Untitled" }
            PocketFile(uri, name, inferMime(name), row.optLong("time"))
        }
    }.getOrDefault(emptyList())
}
