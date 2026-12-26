package dev.dheeraj.pocket.scan

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.Serializable
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

internal data class PdfOptions(
    val name: String,
    val size: PaperSize = PaperSize.Auto,
    val compact: Boolean = false,
    val searchable: Boolean = false
) : Serializable

internal data class PreparedScan(
    val filename: String,
    val bytes: Long,
    val pages: Int,
    val pagesWithoutText: Int,
    val id: String = UUID.randomUUID().toString()
) : Serializable

internal data class ExportedScan(val uri: String, val title: String, val bytes: Long, val pages: Int) : Serializable

internal class ScanFailure(val explanation: String) : Exception(explanation)

internal enum class InputSource { Picker, SystemCamera }

internal suspend fun <T> Task<T>.awaitScanResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (!continuation.isActive) return@addOnCompleteListener
        if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IOException("Task cancelled"))
    }
}

private const val MIB = 1024L * 1024L
private const val MAX_FILE = 64L * MIB
private const val EXPIRE_MS = 24L * 60L * 60L * 1000L

/** Private originals never go into shared media. The picker receives only the finished PDF. */
internal class ScanStorage(private val context: Context, private val session: String) {
    private val root = File(context.cacheDir, "scan-work")
    private val dir = File(root, session)
    private val cameraDir = File(context.cacheDir, "scan-camera")
    private val camera = File(cameraDir, "$session.jpg")
    private val staged = File(dir, "ready.pdf")
    private val resolver get() = context.contentResolver
    private val lowMemory = Runtime.getRuntime().maxMemory() < 176L * MIB
    private val decodeSlots = Semaphore(if (lowMemory) 1 else 2)

    fun expireOldWork() {
        val cutoff = System.currentTimeMillis() - EXPIRE_MS
        root.listFiles()?.filter { it != dir && it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        cameraDir.listFiles()?.filter { it != camera && it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    fun delete() {
        camera.delete()
        dir.deleteRecursively()
    }

    fun discardPdf() { staged.delete() }
    fun discardCamera() { camera.delete() }

    fun cameraUri(): Uri {
        cameraDir.mkdirs()
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", camera)
    }

    suspend fun capture(jpeg: ByteArray): ScanPage = withContext(Dispatchers.IO) {
        storePage(detect = true) { jpeg.inputStream() }
    }

    suspend fun import(uri: Uri, source: InputSource): ScanPage = withContext(Dispatchers.IO) {
        when (source) {
            InputSource.Picker -> {
                require(uri.scheme == "content")
                require(uri.authority != "${context.packageName}.fileprovider")
            }
            InputSource.SystemCamera -> require(uri == cameraUri())
        }
        try {
            storePage { resolver.openInputStream(uri) ?: throw IOException("Unavailable image") }
        } finally {
            if (source == InputSource.SystemCamera) camera.delete()
        }
    }

    private suspend fun storePage(detect: Boolean = false, open: () -> InputStream): ScanPage {
        if (!dir.isDirectory && !dir.mkdirs()) throw ScanFailure("Free some space to import these pages.")
        if (dir.listFiles()?.sumOf { it.length() } ?: 0L >= 512L * MIB) {
            throw ScanFailure("This scan has reached 512 MB. Save this PDF and start another.")
        }
        val saved = File(dir, UUID.randomUUID().toString())
        try {
            open().use { input ->
                saved.outputStream().buffered().use { out ->
                    val block = ByteArray(64 * 1024)
                    val available = (dir.usableSpace - 16 * MIB).coerceAtLeast(0L)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(block)
                        if (read < 0) break
                        total += read
                        if (total > MAX_FILE) throw ScanFailure("Choose a photo smaller than 64 MB.")
                        if (total > available) throw ScanFailure("Free some space before adding more pages.")
                        out.write(block, 0, read)
                    }
                }
            }
            val orientation = runCatching {
                ExifInterface(saved).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
            }.getOrDefault(1)
            val page = ScanPage(saved.name, orientation)
            // Bounds alone accept damaged files. Verify a small decode before adding a page.
            val check = render(page, if (detect) 320 else 180)
            try {
                // Keep the original available to Reset, even when all four edges are clear.
                val crop = if (detect) check.findDocument(strict = true) else null
                return if (crop == null) page else page.copy(crop = crop)
            } finally {
                check.recycle()
            }
        } catch (failure: Throwable) {
            saved.delete()
            throw failure
        }
    }

    suspend fun render(page: ScanPage, maxEdge: Int): Bitmap = decodeSlots.withPermit {
        withContext(Dispatchers.IO) {
            val file = File(dir, page.source).path
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) throw ScanFailure("This photo is unavailable. Import it again or remove the page.")
            val native = page.projection(w, h, maxOf(w, h))
            val longSide = maxOf(native.width, native.height)
            val pixelLimit = when {
                maxEdge <= 300 -> 400_000L
                lowMemory -> 3_000_000L
                maxEdge <= 1440 -> 3_500_000L
                else -> 6_400_000L
            }
            var sample = 1
            while (longSide / sample > maxEdge * 1.7f ||
                (w.toLong() / sample) * (h.toLong() / sample) > pixelLimit
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val bitmap = BitmapFactory.decodeFile(file, options)
                ?: throw ScanFailure("This image couldn’t be opened. Choose a different photo.")
            val result = try {
                currentCoroutineContext().ensureActive()
                val projection = page.projection(bitmap.width, bitmap.height, maxEdge)
                val width = projection.width.toFloat()
                val height = projection.height.toFloat()
                val dst = floatArrayOf(0f, 0f, width, 0f, width, height, 0f, height)
                val matrix = Matrix()
                if (!matrix.setPolyToPoly(projection.source, 0, dst, 0, 4)) {
                    throw ScanFailure("These edges are too close together. Try resetting the crop.")
                }
                Bitmap.createBitmap(projection.width, projection.height, Bitmap.Config.ARGB_8888).also {
                    val canvas = Canvas(it)
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                }
            } finally {
                bitmap.recycle()
            }
            if (page.finish != Finish.Original) {
                val map = result.withThumbnail(256, ::ToneMap)
                val line = IntArray(result.width)
                for (row in 0 until result.height) {
                    if (row % 32 == 0) currentCoroutineContext().ensureActive()
                    result.getPixels(line, 0, line.size, 0, row, line.size, 1)
                    map.apply(line, row, result.height, page.finish)
                    result.setPixels(line, 0, line.size, 0, row, line.size, 1)
                }
            }
            result
        }
    }

    private suspend fun recognize(reader: TextRecognizer, image: Bitmap): List<TextLine> {
        try {
            val result = withTimeoutOrNull(45_000) {
                reader.process(InputImage.fromBitmap(image, 0)).awaitScanResult()
            } ?: throw IOException("Text recognition timed out")
            return result.textBlocks.flatMap { block ->
                block.lines.mapNotNull { line ->
                    val box = line.boundingBox ?: return@mapNotNull null
                    if (line.text.isBlank() || box.isEmpty) return@mapNotNull null
                    TextLine(line.text, box.left, box.top, box.right, box.bottom)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw ScanFailure(if (dev.dheeraj.pocket.BuildConfig.FLAVOR == "full")
                "Couldn’t recognise this page. Try again or save without searchable text."
            else "Text recognition isn’t ready. Connect to the internet for the first use, or save without searchable text.")
        }
    }

    private fun reader(): TextRecognizer = try {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    } catch (_: Exception) {
        throw ScanFailure(if (dev.dheeraj.pocket.BuildConfig.FLAVOR == "full")
            "Couldn’t open the text reader. You can still save an image PDF."
        else "Text recognition needs Google Play services. You can still save an image PDF.")
    }

    suspend fun read(page: ScanPage): String = withContext(Dispatchers.IO) {
        val recognizer = reader()
        try {
            val bitmap = render(page, if (lowMemory) 1600 else 2048)
            // Do not recycle a bitmap if a cancelled ML Kit task may still be reading it.
            val lines = recognize(recognizer, bitmap)
            bitmap.recycle()
            lines.joinToString("\n") { it.text }.ifBlank {
                throw ScanFailure("No readable text found. Try a brighter photo or adjust the crop.")
            }
        } finally {
            recognizer.close()
        }
    }

    suspend fun prepare(
        book: ScanBook,
        options: PdfOptions,
        update: suspend (Int) -> Unit
    ): PreparedScan = withContext(Dispatchers.IO) {
        require(book.pages.isNotEmpty())
        val recognizer = if (options.searchable) reader() else null
        val maxEdge = when {
            options.compact -> 1400
            lowMemory -> 1728
            else -> 2400
        }
        var missingText = 0
        try {
            staged.outputStream().buffered(64 * 1024).use { out ->
                val pdf = ScanPdf(out, options.size)
                for ((index, page) in book.pages.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    update(index + 1)
                    val bitmap = render(page, maxEdge)
                    val lines = recognizer?.let { recognize(it, bitmap) }.orEmpty()
                    try {
                        if (recognizer != null && lines.isEmpty()) missingText++
                        currentCoroutineContext().ensureActive()
                        pdf.addPage(bitmap.width, bitmap.height, lines) { stream ->
                            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, if (options.compact) 74 else 92, stream)) {
                                throw IOException("Image compression failed")
                            }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                currentCoroutineContext().ensureActive()
                pdf.finish()
            }
            PreparedScan(options.name, staged.length(), book.pages.size, missingText)
        } catch (failure: Throwable) {
            discardPdf()
            throw failure
        } finally {
            recognizer?.close()
        }
    }

    suspend fun save(uri: Uri, prepared: PreparedScan): ExportedScan = withContext(Dispatchers.IO) {
        if (staged.length() != prepared.bytes || prepared.bytes == 0L) {
            throw ScanFailure("The preview expired. Save the PDF again.")
        }
        val output = try {
            resolver.openOutputStream(uri, "wt")
        } catch (_: IllegalArgumentException) {
            resolver.openOutputStream(uri, "w")
        }
        (output ?: throw IOException("Destination is unavailable")).use { destination ->
            staged.inputStream().buffered().use { input ->
                val copied = input.copyTo(destination, 64 * 1024)
                if (copied != prepared.bytes) throw IOException("Incomplete copy")
            }
        }
        runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull().orEmpty().ifBlank { prepared.filename }
        ExportedScan(uri.toString(), displayName, prepared.bytes, prepared.pages)
    }
}

internal fun Bitmap.findDocument(strict: Boolean = false): Crop? = withThumbnail(320) { pixels, w, h ->
    DocumentEdges.find(w, h, pixels, strict)
}

private inline fun <T> Bitmap.withThumbnail(edge: Int, block: (IntArray, Int, Int) -> T): T {
    val scale = (edge.toFloat() / maxOf(width, height)).coerceAtMost(1f)
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(this, w, h, true)
    try {
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        return block(pixels, w, h)
    } finally {
        if (small !== this) small.recycle()
    }
}
