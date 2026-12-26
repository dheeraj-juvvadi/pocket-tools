package dev.dheeraj.pocket.sync

import android.content.Context
import android.os.SystemClock

internal fun MediaCatalog.outgoing(phone: PhoneMedia,check: () -> Unit,share: Boolean,nearby: Boolean = false): Pair<List<MediaEntry>,ByteArray>? {
    val local = manifest(nearby,share)
    if (local.isEmpty()) return null
    val cover = needsCover()
    var items = local.mapIndexed { i,origin ->
        check()
        val image = if (cover && i < 18 && !origin.item.gone)
            runCatching { phone.preview(origin,192) }.getOrNull()?.takeIf { it.size < 26_000 } else null
        origin.item.copy(image=image)
    }
    var raw = MediaCatalog.encode(items)
    if (raw.size > MediaCatalog.PAGE_LIMIT - 28) {
        items = items.map { it.copy(image=null) }
        raw = MediaCatalog.encode(items)
    }
    require(raw.size <= MediaCatalog.PAGE_LIMIT - 28)
    return items to raw
}

internal class NearbyMedia(
    app: Context, private val wire: SiftWire, private val catalog: MediaCatalog,
    private val share: Boolean, private val check: () -> Unit, private val step: (String) -> Unit,
) {
    private val phone = PhoneMedia(app)
    private val receiver = MediaReceiver(app,catalog)

    /** Take turns between directions so neither a large roll nor a single
     * long movie can starve new screenshots, taps, or a pending disconnect. */
    fun exchange(): Boolean {
        val end = SystemClock.elapsedRealtime() + 16_000L
        var more = false
        var push = share || catalog.hasWithdrawals()
        var pull = true
        var bytes = 0L
        for (pass in 0 until 48) {
            check()
            if (push) {
                val next = catalog.outgoing(phone,check,share,nearby=true)
                if (next == null) push=false
                else {
                    step("Sharing the phone library nearby")
                    wire.pushPage(next.second)
                    catalog.sent("",next.first)
                    push = next.first.size == MediaCatalog.PAGE_SIZE
                }
            }
            if (pull) {
                val raw = wire.nextPage()
                if (raw == null) pull=false
                else {
                    step("Adding Mac photos & videos")
                    val page = MediaCatalog.decode(raw)
                    catalog.ingest(page)
                    wire.pageAccepted()
                    pull = page.size == MediaCatalog.PAGE_SIZE
                }
            }
            val wants = wire.requests()
            for (query in wants) {
                check()
                if (query.offset >= 0) step("Sending originals nearby")
                val data = if (share) query.payload(catalog,phone) else MediaRange.unavailable
                wire.share(query,data)
                bytes += data.size
            }
            val receive = catalog.requests()
            for (item in receive) {
                check()
                val offset = receiver.recover(item) ?: continue
                if (offset >= 0) step("Saving " + item.item.name)
                val query = MediaRange(item.item.id,offset)
                val raw = wire.original(query)
                receiver.accept(raw,query,item.item)
                bytes += raw.size
            }
            more = push || pull || receive.isNotEmpty() || wants.isNotEmpty()
            if (!more || bytes > 128*1024*1024L || SystemClock.elapsedRealtime() >= end) break
        }
        return more
    }
}
