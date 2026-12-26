package dev.dheeraj.pocket.fit

import android.content.Context
import android.net.Uri
import android.os.Bundle
import java.io.File
import java.util.UUID

/** A single, immutable JPEG held only for the lifetime of Android's save picker. */
internal class FitCopy(val id: String, val name: String, val size: Long, val original: Uri) {
    private fun file(context: Context): File {
        require(UUID.fromString(id).toString() == id)
        return File(context.cacheDir, "extras/pending/$id")
    }

    fun write(context: Context, uri: Uri): String {
        val pending = file(context)
        if (size !in 1 until MAX_KB * 1_000L || pending.length() != size) {
            throw FitLimit("Android cleared this copy. Check the preview and tap Save again.")
        }
        return pending.inputStream().use { input ->
            FitEngine.save(context.contentResolver, original, uri, name, size) { out ->
                check(input.copyTo(out) == size)
            }
        }
    }

    fun release(context: Context) { file(context).delete() }

    companion object {
        fun prepare(context: Context, original: Uri, output: FitOutput): FitCopy {
            val bytes = output.checkedBytes()
            val copy = FitCopy(UUID.randomUUID().toString(), output.filename, bytes.size.toLong(), original)
            val target = copy.file(context)
            val folder = requireNotNull(target.parentFile)
            folder.mkdirs()
            val expired = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            folder.listFiles()?.filter { it.lastModified() < expired }?.forEach { it.delete() }
            try {
                target.writeBytes(bytes)
                check(target.length() == copy.size)
                return copy
            } catch (failure: Throwable) {
                target.delete()
                throw failure
            }
        }
    }
}

internal fun fitBookmark(uri: Uri?, draft: FitDraft, pending: FitCopy?) = Bundle().apply {
    putString("source", (pending?.original ?: uri)?.toString())
    putString("limit", draft.limit)
    putBoolean("mb", draft.mb)
    putBoolean("exact", draft.exact)
    putString("w", draft.width)
    putString("h", draft.height)
    putBoolean("crop", draft.framing == Framing.Crop)
    putFloat("x", draft.x)
    putFloat("y", draft.y)
    pending?.let {
        putString("id", it.id)
        putString("name", it.name)
        putLong("size", it.size)
    }
}

internal fun Bundle.fitDraft() = FitDraft(
    limit = getString("limit", "100"), mb = getBoolean("mb"), exact = getBoolean("exact"),
    width = getString("w").orEmpty(), height = getString("h").orEmpty(),
    framing = if (getBoolean("crop")) Framing.Crop else Framing.Fit,
    x = getFloat("x", .5f), y = getFloat("y", .5f)
)
