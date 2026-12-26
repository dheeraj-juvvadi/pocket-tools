package dev.dheeraj.pocket.sync

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException

internal data class MediaRange(val id: String, val offset: Long) {
    init {
        require(MediaEntry.key.matches(id) && (offset == -1L || offset in 0 until MediaEntry.MAX_SIZE && offset % LENGTH == 0L))
    }
    fun token(cipher: RelayPacket) = cipher.id("range/" + id + "/" + offset)
    fun json() = JSONObject().put("id",id).put("offset",offset).toString().toByteArray()

    fun decode(raw: ByteArray, expected: Long): Long? {
        require(raw.size >= 8)
        val total = ByteBuffer.wrap(raw,0,8).long
        if (total == 0L && raw.size == 8) return null
        require(total in 1..MediaEntry.MAX_SIZE)
        if (offset == -1L) require(total <= 54_000L && raw.size == 8 + total.toInt())
        else require(total > offset && (expected == -1L || expected == total) &&
            raw.size == 8 + minOf(LENGTH,total-offset).toInt())
        return total
    }

    fun payload(catalog: MediaCatalog, media: PhoneMedia): ByteArray {
        val origin = catalog.origin(id) ?: return unavailable
        return try {
            if (offset == -1L) {
                val image = media.preview(origin) ?: return unavailable
                encode(image.size.toLong(),image)
            } else {
                val total = origin.item.size
                if (offset >= total) return unavailable
                val bytes = media.range(origin,offset,minOf(total-offset,LENGTH).toInt()) ?: return unavailable
                encode(total,bytes)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { unavailable }
    }

    companion object {
        const val LENGTH = 2_097_152L
        const val WINDOW = 5
        const val LIMIT = 2_097_152 + 8 + 28
        val unavailable get() = ByteArray(8)
        fun encode(total: Long, data: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + data.size).putLong(total).put(data).array()
        fun read(bytes: ByteArray): MediaRange {
            val raw = JSONObject(String(bytes,Charsets.UTF_8))
            return MediaRange(raw.getString("id"),raw.getLong("offset"))
        }
    }
}

/** On Android 10+, an IS_PENDING MediaStore item doubles as the resumable
 * staging file. No duplicate multi-GB copy and no broken clip in Gallery. */
internal class MediaReceiver(private val app: Context, private val catalog: MediaCatalog) {
    private val resolver get() = app.contentResolver
    private val state = app.getSharedPreferences("sift-partial", Context.MODE_PRIVATE)
    private fun key(id: String) = catalog.slot + "/" + id
    private val scoped get() = Build.VERSION.SDK_INT >= 29
    private fun collection(item: MediaEntry) = if (item.kind=="video") PhoneMedia.movies else PhoneMedia.pictures
    private fun folder(item: MediaEntry) = if (item.kind=="video") "Movies/Sift/" else "Pictures/Sift/"
    private fun filename(item: MediaEntry): String {
        val name = item.name.substringBeforeLast('.').filter { it.isLetterOrDigit() || it in " -_()." }
            .take(72).trim(' ','.').ifBlank { "Sift" }
        return name + (if (scoped) "" else " " + item.id.take(8)) + "." + item.extension
    }
    private fun mime(item: MediaEntry) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.extension)
        ?.takeIf { it.startsWith(if (item.kind=="video") "video/" else "image/") }
        ?: when (item.extension) {
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "heic","heif","avif","jxl" -> "image/" + item.extension
            "dng" -> "image/x-adobe-dng"
            else -> if (item.kind=="video") "video/mp4" else "image/x-raw"
        }

    private fun uri(id: String): Uri? = state.getString(key(id),null)?.let(Uri::parse)
    private fun start(item: MediaEntry, total: Long): Uri {
        val free = (app.getExternalFilesDir(null) ?: app.filesDir).usableSpace
        if (free > 0 && free < total + 96L * 1024 * 1024) throw SyncFailure(SyncIssue.Write)
        val target = if (scoped) {
            resolver.insert(collection(item),ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,filename(item))
                put(MediaStore.MediaColumns.MIME_TYPE,mime(item))
                put(MediaStore.MediaColumns.RELATIVE_PATH,folder(item))
                if (item.date > 0) put(MediaStore.MediaColumns.DATE_TAKEN,item.date)
                put(MediaStore.MediaColumns.IS_PENDING,1)
            }) ?: throw SyncFailure(SyncIssue.Write)
        } else {
            val part = legacyFile(item,true)
            if (!part.parentFile!!.isDirectory && !part.parentFile!!.mkdirs()) throw SyncFailure(SyncIssue.Write)
            if (!part.exists() && !part.createNewFile()) throw SyncFailure(SyncIssue.Write)
            Uri.fromFile(part)
        }
        if (!state.edit().putString(key(item.id),target.toString()).commit()) {
            if (scoped) resolver.delete(target,null,null)
            throw SyncFailure(SyncIssue.Write)
        }
        return target
    }

    @Suppress("DEPRECATION")
    private fun legacyFile(item: MediaEntry, temporary: Boolean) =
        File(Environment.getExternalStorageDirectory(),folder(item) + if (temporary) "." + filename(item) + ".part" else filename(item))

    private fun mark(item: MediaEntry, target: Uri) {
        catalog.finished(item.id,target)
        state.edit().remove(key(item.id)).apply()
    }

    @Suppress("DEPRECATION")
    private fun publish(item: MediaEntry, target: Uri) {
        if (scoped) {
            if (resolver.update(target,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null) != 1)
                throw SyncFailure(SyncIssue.Write)
            mark(item,target)
        } else {
            val output = legacyFile(item,false)
            if (!output.exists() && !legacyFile(item,true).renameTo(output)) throw SyncFailure(SyncIssue.Write)
            if (output.length() != item.size) throw SyncFailure(SyncIssue.Write)
            val published = resolver.insert(collection(item),ContentValues().apply {
                put(MediaStore.MediaColumns.DATA,output.path)
                put(MediaStore.MediaColumns.MIME_TYPE,mime(item))
                put(MediaStore.MediaColumns.DISPLAY_NAME,output.name)
            }) ?: throw SyncFailure(SyncIssue.Write)
            mark(item,published)
        }
    }

    fun recover(request: MediaDemand): Long? {
        if (request.preview) return -1
        val item = request.item
        val file = uri(item.id)
        if (file != null) {
            if (scoped) {
                val pending = resolver.query(file,arrayOf("is_pending"),null,null,null)?.use {
                    if (it.moveToFirst()) it.getInt(0) else null
                }
                if (pending == 0) {
                    mark(item,file)
                    return null
                }
                if (pending == null) state.edit().remove(key(item.id)).apply()
            }
            val length = if (scoped) runCatching { resolver.openFileDescriptor(file,"r")?.use { it.statSize } }.getOrNull() ?: -1L
                else legacyFile(item,true).length()
            if (length >= request.offset) {
                if (request.offset == item.size && length == item.size) {
                    publish(item,file)
                    return null
                }
                return request.offset
            }
        }
        if (request.offset > 0) catalog.progress(item.id,0,item.size)
        return 0
    }

    fun accept(raw: ByteArray, query: MediaRange, entry: MediaEntry): Long? {
        require(query.id == entry.id && entry.valid())
        val total = query.decode(raw,entry.size)
        if (total == null) {
            if (query.offset == -1L) catalog.preview(entry.id,null) else catalog.unavailable(entry.id)
            return null
        }
        if (query.offset == -1L) {
            val opt = BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(raw,8,raw.size-8,opt)
            require(opt.outMimeType == "image/jpeg" && opt.outWidth in 1..1024 && opt.outHeight in 1..1024)
            catalog.preview(entry.id,raw.copyOfRange(8,raw.size))
            return null
        }
        val target = uri(entry.id) ?: if (query.offset == 0L) start(entry,total) else throw SyncFailure(SyncIssue.Write)
        if (scoped) {
            resolver.openFileDescriptor(target,"rw")?.use {
                val fd = it.fileDescriptor
                if (it.statSize < query.offset) throw SyncFailure(SyncIssue.Write)
                Os.ftruncate(fd,query.offset)
                Os.lseek(fd,query.offset,OsConstants.SEEK_SET)
                var start = 8
                while (start < raw.size) {
                    val n = Os.write(fd,raw,start,raw.size-start)
                    if (n <= 0) throw SyncFailure(SyncIssue.Write)
                    start += n
                }
                Os.fsync(fd)
            } ?: throw SyncFailure(SyncIssue.Write)
        } else {
            RandomAccessFile(legacyFile(entry,true),"rw").use {
                if (it.length() < query.offset) throw SyncFailure(SyncIssue.Write)
                it.setLength(query.offset)
                it.seek(query.offset)
                it.write(raw,8,raw.size-8)
                it.fd.sync()
            }
        }
        val next = query.offset + raw.size - 8
        catalog.progress(entry.id,next,total)
        if (next < total) return next
        publish(entry.copy(size=total),target)
        return null
    }

    /** Disconnection discards only unpublished items owned by this job. */
    fun clear() {
        for ((key,saved) in state.all) {
            if (!key.startsWith(catalog.slot + "/") || saved !is String) continue
            val value = Uri.parse(saved)
            if (scoped && value.authority == MediaStore.AUTHORITY) runCatching {
                resolver.delete(value,"is_pending=1",null)
            }
            state.edit().remove(key).apply()
        }
    }
}
