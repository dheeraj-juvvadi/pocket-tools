package dev.dheeraj.pocket.sync

import android.content.Context
import kotlinx.coroutines.CancellationException

internal data class MediaChanges(
    var active: Boolean = false,
    var waiting: Boolean = false,
    var damaged: Boolean = false,
    var saved: Int = 0,
    var received: Int = 0,
)

/** The same authenticated envelope travels over a nearby connection or
 * through a private, expiring mailbox. Server paths carry no filenames. */
internal class MediaFlow(
    private val context: Context, private val relay: RelayLink, private val catalog: MediaCatalog,
    private val share: Boolean, private val check: () -> Unit, private val onStep: (String) -> Unit,
) {
    private val cipher = RelayPacket(relay)
    private val receiver = MediaReceiver(context,catalog)
    private val phone = PhoneMedia(context)
    private fun seal(data: ByteArray,name: String) = RelayPacket.seal(data,relay.content,relay.slot + "/" + name)
    private fun open(data: ByteArray,name: String) = RelayPacket.open(data,relay.content,relay.slot + "/" + name)

    fun prepare(): Triple<List<MediaEntry>,String,ByteArray>? {
        val (items,raw) = catalog.outgoing(phone,check,share) ?: return null
        val name = "cp/" + cipher.id(Shot.hash(raw.inputStream(),check).first)
        return Triple(items,name,seal(raw,name))
    }

    fun decode(packet: ByteArray, name: String): Pair<List<MediaEntry>,String> {
        val page = open(packet,name)
        val hash = Shot.hash(page.inputStream(),check).first
        require(name == "cm/" + cipher.id(hash))
        return MediaCatalog.decode(page) to hash
    }

    fun exchange(cloud: Storage, paths: Set<String>, budget: Long, mayUpload: Boolean): MediaChanges {
        val changes = MediaChanges()
        var room = budget
        catalog.repair(paths)
        val receipts = paths.filter { it.startsWith("acp/") }
        for (receipt in receipts.take(24)) {
            check()
            val packet = cloud.get(receipt,256) ?: continue
            if (runCatching { cipher.confirm(packet,receipt) }.isFailure) {
                cloud.remove(receipt)
                changes.damaged = true
                continue
            }
            val path = receipt.drop(1)
            catalog.confirm(path)
            if (path in paths) cloud.remove(path)
            cloud.remove(receipt)
        }
        if (receipts.size > 24) changes.active = true
        val pages = paths.filter { it.startsWith("cm/") }.sorted()
        for (name in pages.take(8)) {
            check()
            onStep("Adding Mac photos & videos")
            val packet = cloud.get(name,MediaCatalog.PAGE_LIMIT) ?: continue
            val decoded = try { decode(packet,name) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                changes.damaged = true
                cloud.remove(name)
                continue
            }
            catalog.ingest(decoded.first)
            changes.received += decoded.first.size
            val receipt = "a" + name
            cloud.put(receipt,cipher.receipt(decoded.second,receipt))
            cloud.remove(name)
        }
        if (pages.size > 8) changes.active = true

        val requests = paths.filter { it.startsWith("qp/") }.sorted()
        for (path in requests.take(20)) {
            check()
            if (room < MediaRange.LIMIT) break
            val reply = "bp/" + path.drop(3)
            if (reply !in paths) {
                val envelope = cloud.get(path,512) ?: continue
                val query = runCatching { MediaRange.read(open(envelope,path)) }.getOrNull()
                if (query == null || path != "qp/" + query.token(cipher)) {
                    cloud.remove(path)
                    changes.damaged = true
                    continue
                }
                if (query.offset >= 0) onStep("Sending originals to Sift")
                val data = if (share) query.payload(catalog,phone) else MediaRange.unavailable
                check()
                cloud.put(reply,seal(data,reply))
                room -= data.size + 28
                changes.waiting = true
            }
            cloud.remove(path)
        }
        if (requests.size > 20) changes.active = true

        val requestsHere = catalog.requests()
        if (requestsHere.isEmpty()) removeStale(cloud,paths)
        var blocks = MediaRange.WINDOW
        for (demand in requestsHere) {
            if (!demand.preview && blocks == 0) continue
            var offset = receiver.recover(demand) ?: continue
            val item = demand.item
            var left = if (demand.preview || item.size < 0) 1 else blocks
            var next = offset
            while (left > 0 && (demand.preview || item.size < 0 || offset < item.size)) {
                check()
                val query = MediaRange(item.id,offset)
                val token = query.token(cipher)
                val response = "bm/" + token
                val request = "qm/" + token
                --left
                if (!demand.preview) --blocks
                if (response in paths) {
                    if (next == offset) {
                        val packet = cloud.get(response,MediaRange.LIMIT) ?: break
                        if (!demand.preview) onStep("Saving " + item.name)
                        val raw = runCatching { open(packet,response) }.getOrNull()
                        try {
                            requireNotNull(raw)
                            next = receiver.accept(raw,query,item) ?: -2L
                            if (!demand.preview && next == -2L && raw.size > 8) ++changes.saved
                        } catch (_: IllegalArgumentException) {
                            changes.damaged = true
                        }
                        changes.active = true
                        cloud.remove(response)
                        if (request in paths) cloud.remove(request)
                        if (next == -2L) break
                    }
                } else if (request !in paths && room >= 1024) {
                    cloud.put(request,seal(query.json(),request))
                    room -= 512
                }
                changes.waiting = true
                offset += MediaRange.LENGTH
            }
        }

        if ((share || catalog.hasWithdrawals()) && mayUpload && paths.size < 8000) {
            for (part in 0..2) {
                if (room <= MediaCatalog.PAGE_LIMIT) break
                check()
                val (items,path,packet) = prepare() ?: break
                onStep("Sharing phone library")
                cloud.put(path,packet)
                catalog.sent(path,items)
                room -= packet.size
                if (items.size < MediaCatalog.PAGE_SIZE) break
                changes.active = true
            }
        }
        return changes
    }

    companion object {
        fun removeStale(cloud: Storage,paths: Set<String>) {
            for (path in paths.filter { it.startsWith("qm/") || it.startsWith("bm/") }.take(40)) cloud.remove(path)
        }
        fun incoming(name: String) = name.substringBefore('/') in setOf("m","ap","i","cm","acp","qp","bm","disconnect")
    }
}
