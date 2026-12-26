package dev.dheeraj.pocket.storage

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.dheeraj.pocket.sync.MAX_SHOT
import dev.dheeraj.pocket.sync.ScreenshotFolder
import dev.dheeraj.pocket.sync.Shot
import dev.dheeraj.pocket.sync.ShotLedger
import dev.dheeraj.pocket.sync.SiftLink
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class CopyReceipt(val uri: String, val name: String, val mime: String, val hash: String, val copied: Long) {
    /** Recreate the exact published name, including the content-derived suffix. Unknown older
     * naming schemes, duplicate suffixes and renamed files must be reviewed manually. */
    fun generated(): Boolean = runCatching {
        val stamp = name.removePrefix("Screenshot Sift ").take(19)
        val date = LocalDateTime.parse(stamp, format).toInstant(ZoneOffset.UTC).toEpochMilli()
        val shot = Shot(0, hash, 1, date, name.substringAfterLast('.'))
        name == shot.name && mime == shot.mime && copied > 0
    }.getOrDefault(false)

    fun matches(stream: InputStream, bytes: Long, check: () -> Unit = {}): Boolean {
        if (bytes !in 1L..MAX_SHOT.toLong()) return false
        val result = Shot.hash(stream, check)
        return result.first == hash && result.second.toLong() == bytes
    }

    companion object {
        private val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH.mm.ss", Locale.ROOT)
    }
}

internal data class VerifiedCopy(val receipt: CopyReceipt, val uri: Uri, val bytes: Long, val generation: Long)

/** Runs only after an explicit request. Never enumerate the library, infer ownership from a
 * folder name, mutate a media row, or send a request for something the user hasn't selected. */
@RequiresApi(30)
internal class LegacyCopies(private val app: Context) {
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("sift-sync", Context.MODE_PRIVATE)
    private fun pairing() = SiftLink.decode(prefs.getString("mac", null))
    private val peer = requireNotNull(pairing())

    fun stillPaired(): Boolean = pairing()?.let { it.pin == peer.pin && it.mediaSlot == peer.mediaSlot } == true

    private fun receipts(): List<CopyReceipt> {
        check(stillPaired())
        val ledger = ShotLedger(app)
        return try { ledger.legacyCopies(peer.pin) } finally { ledger.close() }
    }

    suspend fun review(progress: (Int, Int) -> Unit): List<VerifiedCopy> {
        val job = currentCoroutineContext()
        val verified = mutableListOf<VerifiedCopy>()
        val rows = receipts()
        for ((index, receipt) in rows.withIndex()) {
            job.ensureActive()
            if (index % 10 == 0) {
                check(stillPaired())
                progress(index, rows.size)
            }
            verify(receipt)?.let(verified::add)
        }
        check(stillPaired())
        return verified.distinctBy { it.uri }
    }

    suspend fun request(selected: List<VerifiedCopy>): IntentSender {
        require(selected.size in 1..MAX_SELECTION)
        val current = receipts().toSet()
        check(selected.all { it.receipt in current && verify(it.receipt) == it })
        currentCoroutineContext().ensureActive()
        check(stillPaired() && receipts().toSet().containsAll(selected.map { it.receipt }))
        return MediaStore.createTrashRequest(resolver, selected.map { it.uri }, true).intentSender
    }

    private suspend fun verify(receipt: CopyReceipt): VerifiedCopy? {
        if (!receipt.generated()) return null
        val job = currentCoroutineContext()
        return try {
            val uri = Uri.parse(receipt.uri)
            val id = uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            // ScreenshotFolder.publish inserts into the external MediaStore images collection.
            val external = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val primary = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            if (uri != Uri.withAppendedPath(external, id.toString()) &&
                uri != Uri.withAppendedPath(primary, id.toString())) return null
            val before = metadata(receipt, uri, id) ?: return null
            val matches = resolver.openInputStream(uri)?.use {
                receipt.matches(it, before.bytes) { job.ensureActive() }
            }
            if (matches != true) return null
            before.takeIf { metadata(receipt, uri, id) == it }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    private fun metadata(receipt: CopyReceipt, uri: Uri, id: Long): VerifiedCopy? =
        resolver.query(uri, columns, null, null, null)?.use { row ->
            if (row.count != 1 || !row.moveToFirst() || columns.indices.any { row.isNull(it) } ||
                row.getLong(0) != id ||
                row.getString(1) != ScreenshotFolder.ALBUM || row.getString(2) != app.packageName ||
                row.getString(3) != receipt.name || row.getString(4) != receipt.mime ||
                row.getLong(5) !in 1L..MAX_SHOT.toLong() || row.getInt(6) != 0 || row.getInt(7) != 0 ||
                row.getInt(9) != 0 || row.getLong(10) > receipt.copied / 1000 + 1) return@use null
            VerifiedCopy(receipt, uri, row.getLong(5), row.getLong(8))
        }

    companion object {
        const val MAX_SELECTION = 100
        private val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.IS_TRASHED, MediaStore.MediaColumns.GENERATION_MODIFIED, MediaStore.MediaColumns.IS_FAVORITE,
            MediaStore.MediaColumns.DATE_ADDED)
    }
}
