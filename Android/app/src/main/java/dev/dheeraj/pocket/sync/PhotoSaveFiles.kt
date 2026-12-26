package dev.dheeraj.pocket.sync

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import dev.dheeraj.pocket.fit.FitEngine
import dev.dheeraj.pocket.fit.FitInput
import dev.dheeraj.pocket.fit.FitLimit
import dev.dheeraj.pocket.fit.FitSpec
import dev.dheeraj.pocket.photo.Dimensions
import dev.dheeraj.pocket.photo.PhotoFiles
import dev.dheeraj.pocket.photo.PhotoRecipe
import dev.dheeraj.pocket.photo.ReadyPhoto
import dev.dheeraj.pocket.storage.PocketSpace
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The proof and the picker share one immutable export. No second encoding on Save. */
internal class PhotoSaveProof(
    val plan: PhotoSavePlan, val size: Dimensions, val bytes: Long, val quality: Int,
    val preview: Bitmap, private val jpeg: ByteArray? = null, private val ready: ReadyPhoto? = null,
) {
    fun release(cache: File) { ready?.release(cache) }

    fun deliver(context: Context, original: Uri, target: Uri, name: String) {
        val resolver = context.contentResolver
        requireNewPhotoDocument(resolver, original, target)
        if (ready != null) ready.deliver(resolver, context.cacheDir, target)
        else FitEngine.save(resolver, original, target, name, bytes) { it.write(requireNotNull(jpeg)) }
    }
}

/** A provider can expose one file under both a MediaStore URI and a document URI.
 * Only accept the new, empty document returned by Android's create picker. */
private fun requireNewPhotoDocument(resolver: ContentResolver, original: Uri, target: Uri) {
    fun reject(): Nothing = throw FitLimit("Choose a new file to keep the original safe.")
    if (original == target || target.scheme != ContentResolver.SCHEME_CONTENT) reject()
    fun stat(uri: Uri) = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { Os.fstat(it.fileDescriptor) }
    }.getOrNull()?.takeIf { OsConstants.S_ISREG(it.st_mode) }
    val output = stat(target)
    if (output != null) {
        if (output.st_size != 0L) reject()
        val input = stat(original)
        if (input != null && input.st_dev == output.st_dev && input.st_ino == output.st_ino) reject()
    } else {
        val size = runCatching {
            resolver.query(target, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
            }
        }.getOrNull()
        if (size != 0L) reject()
    }
}

/** Stream the complete file including EXIF, colour profile, motion data and unknown formats. */
internal fun savePhotoOriginal(resolver: ContentResolver, original: Uri, target: Uri, name: String, bytes: Long?) {
    requireNewPhotoDocument(resolver, original, target)
    val length = bytes?.takeIf { it > 0L } ?: resolver.openInputStream(original)?.use { input ->
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            count += read
        }
        count.takeIf { it > 0 }
    } ?: throw IOException("Empty photo")
    resolver.openInputStream(original)?.use { input ->
        FitEngine.save(resolver, original, target, name, length) { out ->
            if (input.copyTo(out, 64 * 1024) != length) throw IOException("The photo changed.")
        }
    } ?: throw IOException("Cannot open photo")
}

internal suspend fun preparePhotoCopy(context: Context, input: FitInput, plan: PhotoSavePlan): PhotoSaveProof {
    require(plan.edited)
    val resolver = context.contentResolver
    if (plan.limitKB != null) {
        val result = FitEngine.prepare(resolver, input, FitSpec(plan.limitKB))
        val jpeg = result.checkedBytes()
        return PhotoSaveProof(plan, result.encoded.size, jpeg.size.toLong(), result.encoded.quality, result.preview, jpeg)
    }
    val options = plan.export()
    val cache = context.cacheDir
    // The regular photo exporter uses a private, uniquely named file under photo-export.
    // Reserve room before rendering and release the receipt on every superseded draft.
    val folder = File(cache, "photo-export")
    val ready = PocketSpace.budget(context).open(folder).use { work ->
        work.prepare()
        work.beforeWrite(options.size(input.photo.size).pixels * 4 + 65_536)
        PhotoFiles.prepare(resolver, cache, input.photo, PhotoRecipe(), options) {}
    }
    try {
        currentCoroutineContext().ensureActive()
        val decode = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (ready.size.longest / inSampleSize > 1600) inSampleSize *= 2
        }
        val proof = BitmapFactory.decodeFile(ready.file(cache).path, decode) ?: throw IOException("Invalid JPEG")
        return PhotoSaveProof(plan, ready.size, ready.bytes, options.quality, proof, ready = ready)
    } catch (failure: Throwable) {
        ready.release(cache)
        throw failure
    }
}

/** Interactive proof only. Keep it small enough for continuous slider gestures. */
internal suspend fun photoSaveDraft(input: FitInput, plan: PhotoSavePlan): Bitmap {
    val source = input.photo.draft
    val edge = if (plan.limitKB == null) plan.edge else null
    val target = input.photo.size.limited(minOf(edge ?: Int.MAX_VALUE, maxOf(source.width, source.height)))
    val bitmap = Bitmap.createBitmap(target.w, target.h, Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(source, null, android.graphics.Rect(0, 0, target.w, target.h),
            android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        val jpeg = if (plan.limitKB != null) {
            FitEngine.measuredJpeg(FitSpec(plan.limitKB), target, bitmap) { size ->
                Bitmap.createScaledBitmap(bitmap, size.w, size.h, true)
            }.data
        } else {
            java.io.ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, plan.quality ?: 94, it))
                it.toByteArray()
            }
        }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IOException("Invalid JPEG")
    } finally { bitmap.recycle() }
}
