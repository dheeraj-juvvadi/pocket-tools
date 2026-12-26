package dev.dheeraj.pocket.sync

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException

internal data class LocalShot(val uri: Uri, val size: Long, val date: Long, val format: String)
internal data class FolderListing(val files: List<LocalShot>, val oversized: Int = 0)

/** One explicitly selected folder or, separately, the Android media grant. */
internal class ScreenshotFolder(private val context: Context, val tree: Uri) {
    val allMedia get() = tree == PhoneMedia.pictures
    private val resolver: ContentResolver get() = context.contentResolver
    private val parent get() = DocumentsContract.getTreeDocumentId(tree)
    private val folder get() = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
    val children: Uri get() = if (allMedia) PhoneMedia.pictures else DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)

    fun retain() {
        try {
            require(tree.scheme == "content" && DocumentsContract.isTreeUri(tree))
            require(!tree.authority.isNullOrBlank() && tree.authority?.startsWith(context.packageName + ".") != true)
            resolver.takePersistableUriPermission(tree, flags)
        } catch (_: Exception) { throw SyncFailure(SyncIssue.Folder) }
    }

    fun release() { if (allMedia) return; runCatching { resolver.releasePersistableUriPermission(tree, flags) } }

    fun name(): String = if (allMedia) "Photos & videos" else runCatching {
        resolver.query(folder, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()?.take(80) ?: "Screenshots"

    fun list(check: () -> Unit = {}): FolderListing {
        if (allMedia) return PhoneMedia(context).screenshots(check)
        val files = ArrayList<LocalShot>()
        val screenshotAlbum = isCaptureName(name())
        var oversized = 0
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        try {
            resolver.query(children, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    check()
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    if (name.startsWith('.') || name.startsWith("Screenshot_Sift_") || name.startsWith("Screenshot Sift ")) continue
                    if (!screenshotAlbum && !isCaptureName(name)) continue
                    if (cursor.getString(2)?.startsWith("image/") != true) continue
                    val format = Shot.format(name) ?: continue
                    val size = cursor.getLong(3)
                    if (size > MAX_SHOT) { oversized++; continue }
                    if (size == 0L && !cursor.isNull(3)) continue
                    val modified = cursor.getLong(4).takeIf { it in 1 until 4_102_444_800_000L } ?: 0L
                    files += LocalShot(DocumentsContract.buildDocumentUriUsingTree(tree, id), size, modified, format)
                }
            } ?: throw SyncFailure(SyncIssue.Folder)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw SyncFailure(SyncIssue.Folder) }
        return FolderListing(files.sortedByDescending { it.date }, oversized)
    }

    fun open(file: LocalShot): InputStream = resolver.openInputStream(file.uri) ?: throw IOException("File unavailable")

    /** Only a complete and verified download becomes visible to other apps. */
    fun publish(shot: Shot, file: File, check: () -> Unit): Uri {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (file.length() != shot.bytes.toLong() || bounds.outWidth !in 1..65535 || bounds.outHeight !in 1..65535 ||
            bounds.outWidth.toLong() * bounds.outHeight > 160_000_000L ||
            (bounds.outMimeType != shot.mime && !(shot.format == "heic" && bounds.outMimeType == "image/heif"))) {
            throw SyncFailure(SyncIssue.Invalid)
        }
        val modern = Build.VERSION.SDK_INT >= 29
        val target = (if (modern) {
            val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, shot.name)
                put(MediaStore.Images.Media.MIME_TYPE, shot.mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM)
                if (shot.date > 0) put(MediaStore.Images.Media.DATE_TAKEN, shot.date)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            resolver.insert(collection, values)
        } else if (allMedia) {
            @Suppress("DEPRECATION")
            val album = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),"Sift")
            if (!album.isDirectory && !album.mkdirs()) throw SyncFailure(SyncIssue.Write)
            val output = File(album,shot.name)
            if (output.exists()) throw SyncFailure(SyncIssue.Write)
            resolver.insert(PhoneMedia.pictures,ContentValues().apply {
                put("_data",output.path)
                put("_display_name",shot.name)
                put("mime_type",shot.mime)
            })
        } else {
            DocumentsContract.createDocument(resolver, folder, shot.mime, shot.name)
        }) ?: throw SyncFailure(SyncIssue.Write)
        var complete = false
        try {
            resolver.openOutputStream(target, "w")?.use { sink ->
                file.inputStream().use { source ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check()
                        val n = source.read(buffer)
                        if (n <= 0) break
                        sink.write(buffer, 0, n)
                    }
                }
            } ?: throw SyncFailure(SyncIssue.Write)
            check()
            if (modern && resolver.update(target, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null) != 1) throw SyncFailure(SyncIssue.Write)
            complete = true
            return target
        } finally {
            if (!complete) runCatching {
                if (modern || allMedia) resolver.delete(target, null, null) else DocumentsContract.deleteDocument(resolver, target)
            }
        }
    }

    /** Repairs the small crash window between MediaStore publication and the local receipt. */
    fun existing(shot: Shot, check: () -> Unit): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val filter = "_display_name=? AND relative_path=? AND _size=? AND is_pending=0"
        return resolver.query(collection, arrayOf("_id"), filter, arrayOf(shot.name, ALBUM, shot.bytes.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = Uri.withAppendedPath(collection, c.getLong(0).toString())
                if (resolver.openInputStream(uri)?.use { Shot.hash(it, check).first } == shot.hash) return uri
            }
            null
        }
    }

    companion object {
        private val flags get() = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            (if (Build.VERSION.SDK_INT < 29) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        internal val screenNames = listOf("screenshot","screen shot","screen-shot","screen_shot","screencapture",
            "screen capture","screen_capture","longshot","capture d’écran","capture d'écran","captura de pantalla",
            "bildschirmfoto","スクリーンショット","截屏","屏幕截图","스크린샷","tangkapan layar","captura de tela")
        internal fun isCaptureName(value: String): Boolean {
            val name = value.trim().lowercase()
            return screenNames.any { name.startsWith(it) }
        }
        const val ALBUM = "Pictures/Sift/"
        val suggested: Uri get() = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
            "primary:" + Environment.DIRECTORY_PICTURES + "/Screenshots")
        val destination: String get() = if (Build.VERSION.SDK_INT >= 29) "Pictures/Sift" else "your chosen folder"
    }
}
