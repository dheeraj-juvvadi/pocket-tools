package dev.dheeraj.pocket.download.engine

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal interface Shelf {
    class Saved(val uri: String?, val name: String, val bytes: Long)

    /** Copies a finished file to where the user can find it. Existing files are never replaced. */
    suspend fun save(file: File, name: String, extension: String): Saved

    /** Takes back a file saved for a download that was cancelled at the last moment. */
    suspend fun discard(saved: Saved)
}

/** Downloads/Pocket, through MediaStore where it exists and as a plain file before Android 10. */
internal class DownloadsShelf(private val context: Context) : Shelf {
    private val resolver = context.contentResolver

    override suspend fun save(file: File, name: String, extension: String): Shelf.Saved = withContext(Dispatchers.IO) {
        // MediaStore appends a second extension when the type doesn't match its own table, so ask that table first.
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: MediaTypes.mimeOf(extension)
        if (Build.VERSION.SDK_INT >= 29) insert(file, "$name.$extension", mime) else copy(file, name, extension, mime)
    }

    override suspend fun discard(saved: Shelf.Saved) = withContext(Dispatchers.IO) {
        if (saved.uri != null) resolver.delete(Uri.parse(saved.uri), null, null)
        if (Build.VERSION.SDK_INT < 29) File(legacyFolder(), saved.name).delete()
    }

    @RequiresApi(29)
    private suspend fun insert(file: File, name: String, mime: String): Shelf.Saved {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (e: IllegalStateException) {
            throw EngineException(EngineError.STORAGE, "No shared storage", e)
        } ?: throw EngineException(EngineError.STORAGE, "Insert refused")
        var kept = false
        try {
            onDisk(file.parentFile) {
                val out = resolver.openOutputStream(uri, "w") ?: throw IOException("No stream")
                out.use { file.inputStream().use { input -> input.copyUntilCancelled(it) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            kept = true
        } finally {
            if (!kept) resolver.delete(uri, null, null)
        }
        // MediaStore picks another name when this one is taken.
        val actual = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        return Shelf.Saved(uri.toString(), actual ?: name, file.length())
    }

    private suspend fun copy(file: File, name: String, extension: String, mime: String): Shelf.Saved {
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw EngineException(EngineError.STORAGE_PERMISSION)
        }
        val folder = legacyFolder()
        val target = generateSequence(0) { it + 1 }
            .map { File(folder, if (it == 0) "$name.$extension" else "$name ($it).$extension") }
            .first { !it.exists() }
        var kept = false
        try {
            onDisk(folder) {
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException("No folder")
                target.outputStream().use { out -> file.inputStream().use { it.copyUntilCancelled(out) } }
            }
            kept = true
        } finally {
            if (!kept) target.delete()
        }
        val uri = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { next ->
                MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime)) { _, uri -> if (next.isActive) next.resume(uri) }
            }
        }
        return Shelf.Saved(uri?.toString(), target.name, target.length())
    }

    @Suppress("DEPRECATION")
    private fun legacyFolder() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)

    private suspend fun InputStream.copyUntilCancelled(out: OutputStream) {
        val buffer = ByteArray(256 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = read(buffer)
            if (count < 0) return
            out.write(buffer, 0, count)
        }
    }

    private companion object {
        const val FOLDER = "Pocket"
        const val SCAN_TIMEOUT_MS = 10_000L
    }
}

internal object FileNames {
    private const val MAX_BYTES = 180
    private const val FORBIDDEN = "\\/:*?\"<>|"
    private val spaces = Regex("\\s+")

    /** A readable name that every Android file system accepts, with room left for " (1)" and an extension. */
    fun clean(title: String): String {
        val text = StringBuilder()
        var bytes = 0
        for (point in spaces.replace(title, " ").trim().codePoints().toArray()) {
            val type = Character.getType(point).toByte()
            // Joiners shape Indic scripts and emoji. Every other invisible character can disguise a name.
            val joiner = point == 0x200C || point == 0x200D
            val hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE || type == Character.PRIVATE_USE
            if (hidden && !joiner) continue
            val piece = if (point < 128 && point.toChar() in FORBIDDEN) " " else String(Character.toChars(point))
            bytes += piece.toByteArray().size
            if (bytes > MAX_BYTES) break
            text.append(piece)
        }
        return spaces.replace(text, " ").trim(' ', '.').ifEmpty { "Video" }
    }
}
