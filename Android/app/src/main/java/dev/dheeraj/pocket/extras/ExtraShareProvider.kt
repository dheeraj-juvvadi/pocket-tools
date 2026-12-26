package dev.dheeraj.pocket.extras

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Lets another app read a finished file that the person chose to share. Nothing else is reachable. */
class ExtraShareProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Shared files are read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = when (uri.lastPathSegment?.substringAfterLast('.')) {
        "pdf" -> "application/pdf"
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    override fun query(uri: Uri, projection: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
        val file = file(uri)
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) file.length() else file.name })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = throw UnsupportedOperationException()

    private fun file(uri: Uri): File {
        val root = outputRoot(requireNotNull(context)).canonicalFile
        val file = File(root, uri.path.orEmpty()).canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) throw FileNotFoundException()
        return file
    }

    companion object {
        internal fun outputRoot(context: Context) = File(context.cacheDir, "extras/out")

        /** Returns null when the host app has not declared this provider. */
        internal fun uriFor(context: Context, file: File): Uri? {
            val authority = context.packageName + ".extras.share"
            if (context.packageManager.resolveContentProvider(authority, 0) == null) return null
            return Uri.Builder().scheme("content").authority(authority)
                .path(file.relativeTo(outputRoot(context)).path).build()
        }
    }
}
