package dev.dheeraj.pocket.download.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What the queue needs to find the same media again after a restart. Links to the media itself expire. */
internal data class DownloadRequest(
    val page: String,
    val itemId: String,
    val index: Int?,
    val qualityId: String,
    val kind: Quality.Kind,
    val height: Int?,
)

internal data class StoredDownload(val record: DownloadRecord, val request: DownloadRequest)

/** Keeps the queue and history in one private JSON file. */
internal class HistoryStore(private val file: File) {
    /** An unreadable file is treated as empty, and unreadable entries are skipped. */
    fun load(): List<StoredDownload> {
        val entries = try {
            JSONObject(file.readText()).getJSONArray("downloads")
        } catch (_: IOException) {
            return emptyList()
        } catch (_: JSONException) {
            return emptyList()
        }
        return (0 until entries.length()).mapNotNull { index ->
            try {
                read(entries.getJSONObject(index))
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /** Writes a new file and swaps it in, so a crash never leaves half a history. */
    fun save(downloads: List<StoredDownload>) {
        val entries = JSONArray()
        downloads.forEach { entries.put(write(it)) }
        val fresh = File(file.path + ".new")
        file.parentFile?.mkdirs()
        FileOutputStream(fresh).use { out ->
            out.write(JSONObject().put("version", 1).put("downloads", entries).toString().toByteArray())
            out.fd.sync()
        }
        Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun write(download: StoredDownload): JSONObject = with(download.record) {
        JSONObject()
            .put("id", id).put("title", title).put("source", source).put("page", pageUrl).put("thumbnail", thumbnail)
            .put("kind", kind.name).put("label", qualityLabel).put("extension", fileExtension).put("state", state.name)
            .put("file", fileName).put("uri", contentUri).put("bytes", bytes).put("error", error?.name)
            .put("created", createdAt).put("finished", finishedAt)
            .put("item", download.request.itemId).put("index", download.request.index)
            .put("quality", download.request.qualityId).put("height", download.request.height)
    }

    private fun read(json: JSONObject): StoredDownload {
        fun text(name: String) = json.opt(name) as? String
        fun number(name: String) = (json.opt(name) as? Number)?.toLong()
        val kind = Quality.Kind.valueOf(json.getString("kind"))
        val page = json.getString("page")
        val record = DownloadRecord(
            id = json.getString("id"), title = json.getString("title"), source = json.getString("source"), pageUrl = page,
            thumbnail = text("thumbnail"), kind = kind, qualityLabel = json.getString("label"),
            fileExtension = json.getString("extension"), state = DownloadState.valueOf(json.getString("state")),
            fileName = text("file"), contentUri = text("uri"), bytes = number("bytes"),
            error = text("error")?.let { name -> EngineError.entries.firstOrNull { it.name == name } ?: EngineError.UNKNOWN },
            createdAt = json.getLong("created"), finishedAt = number("finished"),
        )
        val request = DownloadRequest(
            page = page, itemId = json.getString("item"), index = number("index")?.toInt(),
            qualityId = json.getString("quality"), kind = kind, height = number("height")?.toInt(),
        )
        return StoredDownload(record, request)
    }
}
