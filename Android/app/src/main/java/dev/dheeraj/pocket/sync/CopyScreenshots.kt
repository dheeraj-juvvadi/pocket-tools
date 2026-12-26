package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal data class CopyStats(val sent: Int = 0, val received: Int = 0, val skipped: Int = 0)
internal data class SyncStep(val label: String, val stats: CopyStats)

/** Network and storage are deliberately sequential. Memory is bounded by a small page of metadata
 * and a 64 KiB stream buffer, regardless of the number or file size of the screenshots. */
internal class CopyScreenshots(
    private val context: Context,
    private val folder: ScreenshotFolder,
    private val ledger: ShotLedger,
    private val pin: String,
    private val check: () -> Unit,
    private val step: (SyncStep) -> Unit,
) {
    private var stats = CopyStats()

    fun exchange(wire: SiftWire, listing: FolderListing, pull: Boolean = true): CopyStats {
        stats = CopyStats(skipped = listing.oversized)
        var scanned = 0
        for (files in listing.files.asSequence().chunked(96)) {
            val offers = LinkedHashMap<String, Pair<LocalShot,Shot>>()
            val cached = ledger.cachedBatch(files)
            for (file in files) {
                check()
                ++scanned
                if (scanned % 10 == 1) step(SyncStep("Checking " + scanned + " of " + listing.files.size, stats))
                val shot = try {
                    cached[file.uri.toString()]?.let { Shot(0,it,file.size.toInt(),file.date,file.format) } ?: folder.open(file).use {
                        val (hash, size) = Shot.hash(it, check)
                        if (file.size > 0 && size.toLong() != file.size) throw IOException("Image changed")
                        Shot(0,hash,size,file.date,file.format).also { record -> ledger.stamp(file,record) }
                    }
                } catch (_: IOException) {
                    stats = stats.copy(skipped = stats.skipped + 1)
                    continue
                }
                offers.putIfAbsent(shot.hash, file to shot)
            }
            val known = ledger.known(pin, offers.keys)
            val pending = offers.keys.filterNot { it in known }
            if (pending.isEmpty()) continue
            val need = wire.missing(pending)
            for (hash in pending) {
                val (file,shot) = offers.getValue(hash)
                check()
                if (hash !in need) {
                    ledger.note(pin, shot, 0)
                    continue
                }
                step(SyncStep("Sending to Sift",stats))
                val source = try { folder.open(file) } catch (_: IOException) {
                    stats = stats.copy(skipped = stats.skipped + 1)
                    continue
                }
                when (source.use { wire.put(shot, it) }) {
                    true -> {
                        ledger.note(pin,shot,-1)
                        stats = stats.copy(sent = stats.sent + 1)
                    }
                    false -> ledger.note(pin,shot,0)
                    null -> {
                        ledger.invalidate(file)
                        stats = stats.copy(skipped = stats.skipped + 1)
                    }
                }
            }
        }
        if (pull) download(wire)
        wire.finish(stats.received)
        return stats
    }

    private fun download(wire: SiftWire) {
        step(SyncStep("Checking your Mac",stats))
        var after = 0L
        do {
            check()
            val (list,next) = wire.list(after)
            val known = ledger.known(pin, list.map { it.hash })
            for (shot in list.distinctBy { it.hash }) {
                if (shot.hash in known) continue
                check()
                step(SyncStep("Saving from Sift",stats))
                val existing = store { folder.existing(shot,check) }
                if (existing != null) {
                    ledger.note(pin,shot,1,existing)
                    continue
                }
                val temp = File(context.cacheDir,"sift-download.part")
                if (context.cacheDir.usableSpace < shot.bytes * 2L + 16L * 1024 * 1024) throw SyncFailure(SyncIssue.Write)
                try {
                    if (!wire.get(shot,temp)) {
                        stats = stats.copy(skipped = stats.skipped + 1)
                        continue
                    }
                    val uri = store { folder.publish(shot,temp,check) } ?: throw SyncFailure(SyncIssue.Write)
                    ledger.note(pin,shot,1,uri)
                    stats = stats.copy(received = stats.received + 1)
                } finally { temp.delete() }
            }
            after = next
        } while (after != 0L)
    }

    private fun store(block: () -> Uri?): Uri? = try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (issue: SyncFailure) { throw issue }
        catch (_: Exception) { throw SyncFailure(SyncIssue.Write) }
}
