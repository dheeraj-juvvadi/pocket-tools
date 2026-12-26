package dev.dheeraj.pocket.sync

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import java.io.ByteArrayOutputStream

internal enum class MediaAccess { None, Selected, All }

/** Only enumerate what the system photo grant exposes. The synthetic external
 * volume includes mounted SD cards. Ignore items still being written and the
 * two Sift destinations so imports can never bounce back to their origin. */
internal class PhoneMedia(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val modern get() = Build.VERSION.SDK_INT >= 29
    private fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val selected get() = Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    private val images get() = if (Build.VERSION.SDK_INT >= 33) has(Manifest.permission.READ_MEDIA_IMAGES)
        else has(Manifest.permission.READ_EXTERNAL_STORAGE)
    private val videos get() = if (Build.VERSION.SDK_INT >= 33) has(Manifest.permission.READ_MEDIA_VIDEO)
        else has(Manifest.permission.READ_EXTERNAL_STORAGE)
    val access get() = when {
        images && videos -> MediaAccess.All
        selected || images || videos -> MediaAccess.Selected
        else -> MediaAccess.None
    }

    @Suppress("DEPRECATION")
    private val columns = arrayOf("_id","_display_name","_size","date_modified","datetaken","date_added",
        if (modern) "relative_path" else "_data","mime_type")

    private fun from(row: Cursor, collection: Uri, video: Boolean): MediaOrigin? {
        val display = row.getString(1) ?: return null
        val size = row.getLong(2)
        if (display.startsWith('.') || size !in 1..MediaEntry.MAX_SIZE) return null
        val folder = row.getString(6).orEmpty()
        if (folder.contains("Pictures/Sift/",true) || folder.contains("Movies/Sift/",true) ||
            display.startsWith("Screenshot_Sift_") || display.startsWith("Screenshot Sift ") ||
            display == "Pair Pocket.png") return null
        val name = display.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("")
        val kind = MediaEntry.kindFor(name.substringAfterLast('.', "").lowercase()) ?: return null
        if ((kind == "video") != video || name.toByteArray().size > 768) return null
        val mime = row.getString(7).orEmpty()
        if (!mime.startsWith(if (video) "video/" else "image/")) return null
        val uri = ContentUris.withAppendedId(collection,row.getLong(0))
        val stamp = row.getLong(4).takeIf { it > 0 } ?: (row.getLong(5).takeIf { it > 0 } ?: row.getLong(3)) * 1000
        val id = token(digest("phone/" + uri + "/" + size + "/" + row.getLong(3) + "/" + name))
        return MediaOrigin(MediaEntry(id,name,kind,size,stamp.coerceIn(0L,32_503_680_000_000L)),uri)
    }

    private fun selection() = when {
        Build.VERSION.SDK_INT >= 30 -> "is_pending=0 AND is_trashed=0"
        modern -> "is_pending=0"
        else -> "_size>0"
    }

    fun generation(): String? {
        if (Build.VERSION.SDK_INT < 30 || access != MediaAccess.All) return null
        return runCatching {
            MediaStore.getExternalVolumeNames(context).sorted().joinToString("/") { volume ->
                volume + ":" + MediaStore.getVersion(context,volume) + ":" + MediaStore.getGeneration(context,volume)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun scan(check: () -> Unit, emit: (MediaOrigin) -> Unit) {
        for (video in listOf(false,true)) {
            if (!(if (video) videos else images) && !selected) continue
            val collection = if (video) movies else pictures
            resolver.query(collection,columns,selection(),null,null)?.use { rows ->
                while (rows.moveToNext()) {
                    check()
                    from(rows,collection,video)?.let(emit)
                }
            } ?: throw SyncFailure(SyncIssue.Folder)
        }
    }

    /** Indexed provider filters avoid walking an entire camera roll for
     * each short sync. Android's selected-photos grant still applies. */
    fun screenshots(check: () -> Unit): FolderListing {
        if (!images && !selected) return FolderListing(emptyList())
        val path = if (modern) "relative_path" else "_data"
        val filter = selection() + " AND (" + path + " LIKE '%screenshot%/' OR " +
            path + " LIKE '%/Screenshots/%' OR " + ScreenshotFolder.screenNames.joinToString(" OR ") { "_display_name LIKE ?" } + ")"
        val files = mutableListOf<LocalShot>()
        var oversized = 0
        val args = ScreenshotFolder.screenNames.map { it + "%" }.toTypedArray()
        resolver.query(pictures,columns,filter,args,"date_modified DESC")?.use { rows ->
            while (rows.moveToNext()) {
                check()
                val origin = from(rows,pictures,false) ?: continue
                val format = Shot.format(origin.item.name) ?: continue
                if (origin.item.size > MAX_SHOT) { oversized++; continue }
                files += LocalShot(origin.uri,origin.item.size,(rows.getLong(3) * 1000).coerceIn(0,4_102_444_799_999L),format)
            }
        }
        return FolderListing(files,oversized)
    }

    private fun verified(origin: MediaOrigin): Boolean {
        val video = origin.item.kind == "video"
        val collection = if (video) movies else pictures
        if (!(if (video) videos else images) && !selected) return false
        return resolver.query(origin.uri,columns,selection(),null,null)?.use {
            it.moveToFirst() && from(it,collection,video)?.item?.id == origin.item.id
        } == true
    }

    fun range(origin: MediaOrigin, offset: Long, length: Int): ByteArray? {
        if (!verified(origin)) return null
        val bytes = ByteArray(length)
        val handle = resolver.openFileDescriptor(origin.uri,"r") ?: return null
        android.os.ParcelFileDescriptor.AutoCloseInputStream(handle).use { stream ->
            if (stream.channel.size() != origin.item.size) return null
            stream.channel.position(offset)
            var position = 0
            while (position < length) {
                val n = stream.read(bytes,position,length-position)
                if (n <= 0) return null
                position += n
            }
        }
        return bytes.takeIf { verified(origin) }
    }

    fun preview(origin: MediaOrigin, edge: Int = 400): ByteArray? {
        if (!verified(origin)) return null
        return thumbnail(origin.uri,origin.item.kind == "video",edge)
    }
    fun thumbnail(uri: Uri, video: Boolean, edge: Int = 400): ByteArray? {
        val bitmap = if (modern) resolver.loadThumbnail(uri,Size(edge,edge),null)
        else if (video) {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(context,uri)
                if (Build.VERSION.SDK_INT >= 27)
                    reader.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,edge,edge)
                else reader.frameAtTime
            } finally { reader.release() }
        } else {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds=true; inSampleSize=1 }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) }
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            while (maxOf(options.outWidth,options.outHeight)/options.inSampleSize > edge * 2) options.inSampleSize *= 2
            options.inJustDecodeBounds=false
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) }
        } ?: return null
        try {
            val output = ByteArrayOutputStream()
            val largest = maxOf(bitmap.width,bitmap.height)
            val resized = if (largest <= edge) bitmap else Bitmap.createScaledBitmap(bitmap,
                maxOf(1,bitmap.width*edge/largest),maxOf(1,bitmap.height*edge/largest),true)
            try {
                if (!resized.compress(Bitmap.CompressFormat.JPEG,73,output)) return null
                if (output.size() > 54_000) {
                    output.reset()
                    if (!resized.compress(Bitmap.CompressFormat.JPEG,44,output)) return null
                }
                return output.toByteArray().takeIf { it.size <= 54_000 }
            } finally { if (resized != bitmap) resized.recycle() }
        } finally { bitmap.recycle() }
    }

    companion object {
        val pictures: Uri get() = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val movies: Uri get() = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val permissions: Array<String> get() = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO)
            Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
}
