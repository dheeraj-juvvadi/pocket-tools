package dev.dheeraj.pocket.sync

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal data class CopyStats(val sent: Int = 0, val received: Int = 0, val skipped: Int = 0, val queued: Int = 0, val indexed: Int = 0)
internal data class SyncStep(val label: String, val stats: CopyStats)

/** Network and storage are deliberately sequential. Memory is bounded by a small page of metadata
 * and one encrypted record or streaming buffer at a time, regardless of image size. */
internal class CopyScreenshots(
    private val context: Context,
    private val folder: ScreenshotFolder,
    private val ledger: ShotLedger,
    private val pin: String,
    private val check: () -> Unit,
    private val step: (SyncStep) -> Unit,
) {
    private var stats = CopyStats()
    var queueSnapshot: Map<String,Int> = emptyMap()
        private set
    var remainingBytes: Long = 0
        private set

    fun exchange(wire: SiftWire, listing: FolderListing, pull: Boolean = true, media: () -> Unit = {}): CopyStats {
        stats = CopyStats(skipped = listing.oversized)
        scan(listing) { offers ->
            val known = ledger.known(pin, offers.keys)
            val pending = offers.keys.filterNot { it in known }
            if (pending.isEmpty()) return@scan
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
        media()
        wire.finish(stats.received)
        return stats
    }

    private inline fun scan(listing: FolderListing, consume: (LinkedHashMap<String, Pair<LocalShot,Shot>>) -> Unit) {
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
            consume(offers)
        }
    }

    fun exchange(cloud: Storage, relay: RelayLink, listing: FolderListing): CopyStats {
        stats = CopyStats(skipped=listing.oversized)
        val cipher = RelayPacket(relay)
        val files = cloud.list()
        queueSnapshot = files
        if ("disconnect" in files) throw SyncFailure(SyncIssue.Denied)
        var used = files.values.sumOf { it.toLong() }
        var items = files.size
        for (name in files.keys.filter { it.startsWith("ap/") }) {
            check()
            val receipt = cloud.get(name,256) ?: continue
            val hash = cipher.confirm(receipt,name)
            val newlySent = hash !in ledger.known(pin,listOf(hash))
            ledger.confirm(pin,hash)
            if (newlySent) stats = stats.copy(sent=stats.sent+1)
            val path = name.drop(1)
            if (path in files) {
                cloud.remove(path)
                used -= files.getValue(path)
                items--
            }
            cloud.remove(name)
            items--
        }
        for (hash in ledger.pending(pin)) {
            val id = cipher.id(hash)
            if ("p/" + id !in files && "ap/" + id !in files) ledger.unqueue(pin,hash)
        }
        // Drain first. This makes progress even with a full mailbox.
        for (name in files.keys.filter { it.startsWith("m/") }) {
            check()
            val temp = File(context.cacheDir,"sift-download.part")
            val size = files.getValue(name)
            if (context.cacheDir.usableSpace < size * 2L + 16L * 1024 * 1024) throw SyncFailure(SyncIssue.Write)
            try {
                step(SyncStep("Saving from Sift",stats))
                val shot = try {
                    cloud.read(name,MAX_PACKET) { body,length ->
                        temp.outputStream().use { cipher.receive(body,name,length,it,check) }
                    }
                } catch (_: java.security.GeneralSecurityException) { null }
                catch (_: IllegalArgumentException) { null }
                catch (_: org.json.JSONException) { null }
                if (shot == null) {
                    cloud.remove(name)
                    stats = stats.copy(skipped=stats.skipped + 1)
                    continue
                }
                if (shot.hash !in ledger.known(pin,listOf(shot.hash))) {
                    val existing = store { folder.existing(shot,check) }
                    val uri = existing ?: store { folder.publish(shot,temp,check) } ?: throw SyncFailure(SyncIssue.Write)
                    ledger.note(pin,shot,1,uri)
                    stats = stats.copy(received=stats.received+1)
                }
                val receipt = "a" + name
                cloud.put(receipt,cipher.receipt(shot.hash,receipt))
                cloud.remove(name)
                used -= size
            } finally { temp.delete() }
        }
        for (name in files.keys.filter { it.startsWith("i/") }) {
            check()
            step(SyncStep("Updating phone search",stats))
            val packet = cloud.get(name,RecallIndex.MAX_PAGE) ?: continue
            val (digest,rows) = try {
                RecallIndex.decode(packet,name,relay)
            } catch (_: Exception) {
                check()
                cloud.remove(name)
                stats = stats.copy(skipped=stats.skipped+1)
                continue
            }
            val count = RecallIndex.ingest(ledger.writableDatabase,pin,rows)
            stats = stats.copy(indexed=stats.indexed+count)
            val receipt = "a" + name
            check()
            cloud.put(receipt,cipher.receipt(digest,receipt))
            cloud.remove(name)
            used -= packet.size
        }
        val waiting = ledger.pending(pin).toMutableSet()
        scan(listing) { offers ->
            val known = ledger.known(pin,offers.keys)
            for ((hash,pair) in offers) {
                if (hash in known || hash in waiting) continue
                check()
                val (file,shot) = pair
                val name = "p/" + cipher.id(hash)
                if (name !in files) {
                    if (used + shot.bytes + 16_384L > 2_147_483_648L || items >= 8100) throw SyncFailure(SyncIssue.Full)
                    step(SyncStep("Encrypting for Sift",stats))
                    val input = try { folder.open(file) } catch (_: IOException) {
                        stats = stats.copy(skipped=stats.skipped+1)
                        continue
                    }
                    try {
                        input.use { source ->
                            cipher.upload(shot,name,source,check) { length, write ->
                                cloud.write(name,length,write=write)
                                used += length
                                ++items
                            }
                        }
                    } catch (e: SyncFailure) {
                        if (e.issue != SyncIssue.Invalid) throw e
                        ledger.invalidate(file)
                        stats = stats.copy(skipped=stats.skipped+1)
                        continue
                    }
                }
                ledger.queue(pin,hash)
                waiting.add(hash)
                stats = stats.copy(queued=stats.queued+1)
            }
        }
        remainingBytes = 2_147_483_648L - used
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
            wire.confirm(ledger.known(pin,list.map { it.hash }).toList())
            after = next
        } while (after != 0L)
    }

    private fun store(block: () -> Uri?): Uri? = try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (issue: SyncFailure) { throw issue }
        catch (_: Exception) { throw SyncFailure(SyncIssue.Write) }
}
