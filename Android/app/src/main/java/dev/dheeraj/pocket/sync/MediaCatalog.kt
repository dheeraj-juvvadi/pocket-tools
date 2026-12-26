package dev.dheeraj.pocket.sync

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal data class MediaEntry(
    val id: String, val name: String, val kind: String, val size: Long, val date: Long,
    val seq: Long = 0L, val gone: Boolean = false, val image: ByteArray? = null, val words: String? = null,
    val fingerprint: String? = null, val album: String? = null, val detail: String? = null,
    val cover: Int? = null, val shape: String? = null,
) {
    val extension get() = name.substringAfterLast('.', "").lowercase()
    fun valid() = key.matches(id) && name.toByteArray().size in 1..768 &&
        name.none { it.isISOControl() || it == '/' || it == '\\' } &&
        kindFor(extension) == kind && (size == -1L || size in 1..MAX_SIZE) &&
        date in 0..32_503_680_000_000L && seq > 0 && (image?.size ?: 0) <= 54_000 && (words?.toByteArray()?.size ?: 0) <= 400 &&
        ((cover == null && shape == null) || (cover != null && cover in 0..3 && shape in shapes)) &&
        (album == null || AlbumRef.parse(album)!=null) &&
        (detail == null || album != null && AlbumRef.parse(detail)!=null) &&
        (fingerprint == null || fingerprint.length == 44 && runCatching {
            val bytes = Base64.getDecoder().decode(fingerprint)
            bytes.size == 32 && Base64.getEncoder().encodeToString(bytes) == fingerprint
        }.getOrDefault(false))

    fun json() = JSONObject().put("id",id).put("name",name).put("kind",kind).put("size",size)
        .put("date",date).put("seq",seq).put("gone",gone).put("words",words).put("fingerprint",fingerprint).put("album",album).put("detail",detail)
        .put("cover",cover).put("shape",shape)
        .also { if (image != null) it.put("image",Base64.getEncoder().encodeToString(image)) }

    companion object {
        const val MAX_SIZE = 1L shl 42
        val key = Regex("[A-Za-z0-9_-]{43}")
        val shapes = setOf("wide","square","tall")
        private val photos = ("jpg jpeg jpe jfif heic heif png webp gif avif bmp tif tiff dng " +
            "arw orf nef nrw cr2 cr3 raf rw2 pef srw raw jxl jp2 psd hif").split(" ").toSet()
        private val movies = ("mp4 mov m4v mkv webm avi mpg mpeg 3gp 3gpp 3g2 ts mts m2ts " +
            "mxf wmv flv ogv vob dv mpv m2v").split(" ").toSet()
        fun kindFor(ext: String): String? = when (ext) {
            in photos -> "photo"
            in movies -> "video"
            else -> null
        }
        fun read(raw: JSONObject) = MediaEntry(raw.getString("id"),raw.getString("name"),
            raw.getString("kind"),raw.getLong("size"),raw.getLong("date"),raw.getLong("seq"),
            raw.getBoolean("gone"),raw.optString("image").takeIf { it.isNotEmpty() }
                ?.let { Base64.getDecoder().decode(it) },raw.optString("words").takeIf { it.isNotBlank() },
                raw.optString("fingerprint").takeIf { it.isNotBlank() },raw.optString("album").takeIf { it.isNotBlank() },
                raw.optString("detail").takeIf { it.isNotBlank() },
                if (raw.isNull("cover")) null else raw.get("cover") as Int,
                if (raw.isNull("shape")) null else raw.get("shape") as String).also { require(it.valid()) }
    }
}

internal data class MediaOrigin(val item: MediaEntry, val uri: Uri)
internal data class MediaDemand(val item: MediaEntry, val offset: Long) {
    val preview get() = offset == -1L
}
internal data class MediaTile(
    val item: MediaEntry, val local: Uri? = null, val saved: Uri? = null,
    val wanted: Int = 0, val offset: Long = 0, val preview: Int = 0,
)
internal data class MediaShelf(
    val items: List<MediaTile> = emptyList(), val count: Int = 0, val videos: Int = 0, val bytes: Long = 0,
    val pending: Int = 0, val saved: Int = 0, val bulk: Boolean = false,
)
internal data class MediaCounts(val local: Int=0, val mac: Int=0, val pending: Int=0, val saved: Int=0, val bulk: Boolean=false)

/** Only provider URIs originating on this phone can be served. Incoming names
 * are display metadata. Remote manifests cannot change the URI of an origin. */
internal class MediaCatalog(private val db: SQLiteDatabase, val slot: String, private val pin: String? = null,
                            private val screenLimit: Int = 25,
                            private val retirePacks: (String, Set<String>) -> Unit = { _,_ -> }) {
    private inline fun <T> transaction(block: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun count(sql: String, vararg args: String) =
        db.rawQuery(sql,args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun Cursor.entry() = MediaEntry(getString(0),getString(1),getString(2),getLong(3),getLong(4),getLong(5),getInt(6)!=0)

    /** A temp table on the transaction's writer connection keeps a full scan
     * off the Java heap. Keep sequence numbers stable for unchanged captures. */
    fun reconcile(scan: ((MediaOrigin) -> Unit) -> Unit) {
        transaction {
            db.execSQL("CREATE TEMP TABLE IF NOT EXISTS seen_media(id TEXT PRIMARY KEY)")
            db.execSQL("DELETE FROM seen_media")
            db.compileStatement("INSERT OR IGNORE INTO seen_media(id) VALUES(?)").use { seen ->
                db.compileStatement("""INSERT OR REPLACE INTO media_origins(id,uri,name,kind,size,stamp)
                    SELECT ?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM media_origins WHERE id=? AND gone=0)""").use { insert ->
                    scan { origin ->
                        val file = origin.item
                        seen.bindString(1,file.id)
                        seen.execute()
                        insert.bindString(1,file.id)
                        insert.bindString(2,origin.uri.toString())
                        insert.bindString(3,file.name)
                        insert.bindString(4,file.kind)
                        insert.bindLong(5,file.size)
                        insert.bindLong(6,file.date)
                        insert.bindString(7,file.id)
                        insert.execute()
                    }
                }
            }
            db.execSQL("""INSERT OR REPLACE INTO media_origins(id,uri,name,kind,size,stamp,gone)
                SELECT id,'',name,kind,size,stamp,1 FROM media_origins WHERE gone=0 AND id NOT IN(SELECT id FROM seen_media)""")
            db.execSQL("DROP TABLE seen_media")
        }
    }

    fun origin(id: String): MediaOrigin? = db.rawQuery("""SELECT o.id,o.name,o.kind,o.size,o.stamp,o.seq,o.gone,o.uri
        FROM media_origins o JOIN media_deliveries d ON d.slot=? AND d.id=o.id AND d.seq=o.seq
        WHERE o.id=? AND o.gone=0""",arrayOf(slot,id)).use {
        if (it.moveToFirst()) MediaOrigin(it.entry(),Uri.parse(it.getString(7))) else null
    }

    fun hasWithdrawals() = count("""SELECT EXISTS(SELECT 1 FROM media_deliveries d
        JOIN media_origins o ON d.id=o.id WHERE d.slot=? AND d.seq<o.seq AND o.gone=1)""",slot) != 0
    fun needsCover() = count("SELECT EXISTS(SELECT 1 FROM media_deliveries WHERE slot=?)",slot) == 0
    fun manifest(nearby: Boolean = false, share: Boolean = true) = db.rawQuery("""SELECT o.id,o.name,o.kind,o.size,o.stamp,o.seq,o.gone,o.uri,
        (SELECT hash FROM stamps s WHERE s.uri=o.uri AND s.bytes=o.size),
        (SELECT words FROM media_terms t WHERE t.slot='' AND o.gone=0 AND t.id=o.id),
        (SELECT c.score||c.shape FROM media_covers c WHERE c.slot='' AND c.id=o.id AND o.gone=0) FROM media_origins o
        LEFT JOIN media_deliveries d ON d.slot=? AND o.id=d.id
        WHERE (o.gone=1 OR CAST(? AS INTEGER)=1)
        AND ((d.seq IS NULL AND o.gone=0) OR d.seq<o.seq OR (CAST(? AS INTEGER)=1 AND d.page<>''))
        ORDER BY o.gone DESC,o.stamp DESC,o.id LIMIT 512""",arrayOf(slot,if (share) "1" else "0",if (nearby) "1" else "0")).use {
        buildList {
            while (it.moveToNext()) {
                val hint = it.getString(10)
                add(MediaOrigin(it.entry().copy(fingerprint=it.getString(8),words=it.getString(9),
                    cover=hint?.firstOrNull()?.digitToIntOrNull(),shape=hint?.drop(1)),Uri.parse(it.getString(7))))
            }
        }
    }

    fun sent(name: String, items: List<MediaEntry>) = transaction {
        db.compileStatement("INSERT OR REPLACE INTO media_deliveries(slot,id,seq,page) VALUES(?,?,?,?)").use { sql ->
            sql.bindString(1,slot)
            sql.bindString(4,name)
            for (entry in items) {
                sql.bindString(2,entry.id)
                sql.bindLong(3,entry.seq)
                sql.execute()
            }
        }
    }
    fun confirm(name: String) = db.execSQL("UPDATE media_deliveries SET page='' WHERE slot=? AND page=?",arrayOf(slot,name))

    fun repair(paths: Set<String>) {
        val lost = db.rawQuery("SELECT DISTINCT page FROM media_deliveries WHERE slot=? AND page<>''",arrayOf(slot)).use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
        for (name in lost) if (name !in paths && "a" + name !in paths) {
            db.delete("media_deliveries","slot=? AND page=?",arrayOf(slot,name))
        }
    }

    /** Withdrawals beat every earlier page, including any in-flight preview.
     * The sequence stays as a replay guard. Only explicit saves keep a name
     * and location. Those originals belong to the user, outside our cache. */
    private fun withdraw(row: MediaEntry, removed: MutableSet<String>): Boolean {
        val id = arrayOf(slot,row.id)
        db.rawQuery("SELECT seq,album,detail FROM media_remote WHERE slot=? AND id=?",id).use { c ->
            if (c.moveToFirst()) {
                if (c.getLong(0)>=row.seq) return false
                for (index in 1..2) AlbumRef.parse(c.getString(index))?.let { removed.add(it.pack) }
                db.execSQL("UPDATE media_remote SET seq=?,gone=1,"+REDACT+" WHERE slot=? AND id=?",
                    arrayOf<Any>(row.seq,slot,row.id))
            } else {
                db.execSQL("""INSERT INTO media_remote(slot,id,seq,name,kind,size,stamp,gone)
                    VALUES(?,?,?,?,?,1,0,1)""",arrayOf<Any>(slot,row.id,row.seq,
                    if (row.kind=="video") "Unavailable.mp4" else "Unavailable.jpg",row.kind))
            }
        }
        db.delete("media_covers","slot=? AND id=?",id)
        db.delete("media_terms","slot=? AND id=?",id)
        return true
    }

    fun ingest(items: List<MediaEntry>) {
        require(items.size in 1..PAGE_SIZE && items.all { it.valid() } && items.map { it.id }.toSet().size == items.size)
        val all = bulk()
        val removed = mutableSetOf<String>()
        var withdrawn = false
        transaction<Unit> {
            for (row in items) {
                if (row.gone) {
                    if (withdraw(row,removed)) withdrawn = true
                    continue
                }
                val shot = if (ScreenshotFolder.isCaptureName(row.name)) 1 else 0
                val wanted = if (all) 1 else 0
                db.execSQL("""INSERT OR IGNORE INTO media_remote(slot,id,seq,name,kind,size,stamp,gone,image,wanted,album,detail,shot)
                    VALUES(?,?,?,?,?,?,?,0,?,?,?,?,?)""",arrayOf<Any?>(slot,row.id,row.seq,row.name,row.kind,row.size,
                    row.date,row.image,wanted,row.album,row.detail,shot))
                // A newer live revision may restore a scrubbed entry. Keep a
                // locally measured original size and any progress on reissue.
                db.execSQL("""UPDATE media_remote SET seq=?,gone=0,image=coalesce(?,image),preview=0,album=?,detail=?,
                    name=CASE WHEN gone=1 AND saved IS NULL THEN ? ELSE name END,
                    kind=CASE WHEN gone=1 AND saved IS NULL THEN ? ELSE kind END,
                    stamp=CASE WHEN gone=1 AND saved IS NULL THEN ? ELSE stamp END,
                    size=CASE WHEN gone=1 AND saved IS NULL THEN ? ELSE size END,
                    shot=CASE WHEN gone=1 AND saved IS NULL THEN ? ELSE shot END,
                    wanted=CASE WHEN saved IS NOT NULL THEN 0 ELSE max(wanted,?) END
                    WHERE slot=? AND id=? AND seq<?""",arrayOf<Any?>(row.seq,row.image,row.album,row.detail,row.name,
                        row.kind,row.date,row.size,shot,wanted,slot,row.id,row.seq))
                if (pin != null && row.fingerprint != null) {
                    val existing = db.rawQuery("""SELECT uri FROM receipts WHERE pin=? AND hash=? AND direction=1
                        AND uri IS NOT NULL AND EXISTS(SELECT 1 FROM media_remote WHERE slot=? AND id=? AND seq=? AND gone=0)""",
                        arrayOf(pin,row.fingerprint,slot,row.id,row.seq.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
                    if (existing != null) finished(row.id,Uri.parse(existing))
                }
                if (!row.words.isNullOrBlank()) {
                    db.execSQL("""INSERT OR REPLACE INTO media_terms(slot,id,words)
                        SELECT slot,id,? FROM media_remote WHERE slot=? AND id=? AND seq=? AND gone=0""",
                        arrayOf<Any>(row.words,slot,row.id,row.seq))
                }
                if (row.cover!=null && row.shape!=null) {
                    db.execSQL("""INSERT OR REPLACE INTO media_covers(slot,id,score,shape)
                        SELECT slot,id,?,? FROM media_remote WHERE slot=? AND id=? AND seq=? AND gone=0""",
                        arrayOf<Any>(row.cover,row.shape,slot,row.id,row.seq))
                }
            }
            if (items.any { !it.gone && it.image!=null }) trimPreviews()
        }
        if (withdrawn) retirePacks(slot,removed)
    }

    /** Look up individual bytes only for records still available from this peer. */
    fun available(id: String) = count("SELECT 1 FROM media_remote WHERE slot=? AND id=? AND gone=0",slot,id)!=0

    fun stillVisible(ids: List<String>) = ids.distinct().chunked(PAGE_SIZE).all { group ->
        val marks = group.joinToString(",") { "?" }
        count("SELECT count(*) FROM media_remote WHERE slot=? AND (gone=0 OR saved IS NOT NULL) AND id IN ($marks)",
            slot,*group.toTypedArray())==group.size
    }

    /** A one-time upgrade may find old cache files whose rows were withdrawn
     * before pack eviction existed. Return only the unreferenced pack names.
     * Project a small prefix and bound the set by the physical cache size. */
    fun unreferenced(candidates: Set<String>): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val unused=candidates.toMutableSet()
        db.rawQuery("""SELECT substr(album,4,43),substr(detail,4,43) FROM media_remote
            WHERE slot=? AND gone=0 AND album IS NOT NULL""",arrayOf(slot)).use { rows ->
            while (unused.isNotEmpty() && rows.moveToNext()) {
                unused.remove(rows.getString(0))
                if (!rows.isNull(1)) unused.remove(rows.getString(1))
            }
        }
        return unused
    }

    private fun gallerySource(mac: Boolean) = if (mac) "m"+slot else ""
    private fun kindFilter(video: Boolean?) = when (video) {
        true -> " AND kind='video'"
        false -> " AND kind='photo'"
        null -> ""
    }

    // The screenshot limit is shared by photos and videos, before any kind filter.
    private fun screenRows(cap: Int) = """SELECT id,stamp,kind,bytes FROM media_gallery
        WHERE source=? AND shot=1 ORDER BY stamp DESC,id LIMIT $cap"""

    /** Only inline thumbnail bytes are replaceable. Never delete a user's saved originals. */
    fun trimPreviews() {
        db.execSQL("""UPDATE media_remote SET image=NULL,preview=0 WHERE slot=? AND image IS NOT NULL AND
            (gone=1 OR (shot=1 AND id NOT IN (SELECT id FROM media_remote WHERE slot=? AND shot=1
             AND gone=0 ORDER BY stamp DESC,id LIMIT ?)) OR rowid IN (SELECT rowid FROM media_remote
             WHERE slot=? AND image IS NOT NULL ORDER BY stamp DESC,id LIMIT -1 OFFSET 512))""",
            arrayOf<Any>(slot,slot,screenLimit.coerceIn(0,100),slot))
    }

    fun days(mac: Boolean, video: Boolean?): List<Pair<Long,Int>> {
        val source = gallerySource(mac)
        val args = mutableListOf(source)
        val kind = kindFilter(video)
        var rows = "SELECT stamp FROM media_gallery WHERE source=? AND shot=0"+kind
        if (mac && screenLimit>0) {
            args += source
            rows += " UNION ALL SELECT stamp FROM ("+screenRows(screenLimit.coerceAtMost(100))+") WHERE 1"+kind
        }
        // Compute dates in the current time zone, even if the library was imported elsewhere.
        return db.rawQuery("SELECT max(stamp),count(*) FROM ("+rows+")"+
            " GROUP BY CASE WHEN stamp>0 THEN date(stamp/1000,'unixepoch','localtime') ELSE '' END ORDER BY 1 DESC",
            args.toTypedArray()).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getInt(1)) }
            }
    }

    fun counts(): MediaCounts {
        val local = count("SELECT sum(n) FROM media_totals WHERE source=''")
        val bulk = bulk()
        return db.rawQuery("""SELECT sum(n),sum(pending),sum(saved) FROM media_totals
            WHERE source=?""",arrayOf(gallerySource(true))).use {
            if (!it.moveToFirst()) MediaCounts(local=local)
            else MediaCounts(local,it.getInt(0),it.getInt(1),it.getInt(2),bulk)
        }
    }

    private fun chronological(mac: Boolean, video: Boolean?, limit: Int, offset: Int): MediaShelf {
        val source = gallerySource(mac)
        val cap = if (mac) screenLimit.coerceIn(0,100) else 0
        val kind = kindFilter(video)
        // At most cap screenshots can precede the requested page. Every regular item before
        // this position can therefore be skipped, including when dates tie across the two sets.
        val skip = maxOf(0,offset-cap)
        var before = 0
        var upper = Long.MAX_VALUE
        var total = 0
        var videos = 0
        var bytes = 0L
        db.rawQuery("""SELECT bucket,sum(n),sum(CASE WHEN kind='video' THEN n ELSE 0 END),sum(bytes)
            FROM media_totals WHERE source=? AND shot=0 $kind GROUP BY bucket ORDER BY bucket DESC""",
            arrayOf(source)).use { rows ->
            while (rows.moveToNext()) {
                if (total <= skip) {
                    before = total
                    upper = (rows.getLong(0)+1)*BUCKET
                }
                total += rows.getInt(1)
                videos += rows.getInt(2)
                bytes += rows.getLong(3)
            }
        }
        val regularCount = total
        val screens = screenRows(cap)
        if (cap > 0) db.rawQuery("SELECT count(*),sum(kind='video'),sum(bytes) FROM ("+screens+") WHERE 1"+kind,
            arrayOf(source)).use { rows ->
            rows.moveToFirst()
            total += rows.getInt(0)
            videos += rows.getInt(1)
            bytes += rows.getLong(2)
        }
        val counts = if (mac) counts() else MediaCounts()
        val stats = MediaShelf(count=total,videos=videos,bytes=bytes,saved=counts.saved,
            pending=counts.pending,bulk=counts.bulk)
        if (offset >= total) return stats
        val remainder = offset-skip
        // A large import can share a single timestamp. Walk backwards for pages near the
        // end, using the same index in reverse; the final page is always re-ordered below.
        val take = minOf(limit+remainder,regularCount-skip)
        val tail = regularCount-skip-take
        val direction = if (tail < skip-before) "stamp ASC,id DESC" else "stamp DESC,id"
        val args = mutableListOf(source,upper.toString(),take.toString(),minOf(tail,skip-before).toString())
        val regular = """SELECT id,stamp FROM media_gallery WHERE source=? AND shot=0 AND stamp<? $kind
            ORDER BY $direction LIMIT ? OFFSET ?"""
        val page = if (cap == 0) regular else {
            args += source
            args += limit.toString()
            args += remainder.toString()
            """SELECT id,stamp FROM ($regular) UNION ALL SELECT id,stamp FROM ($screens)
                WHERE 1 $kind ORDER BY stamp DESC,id LIMIT ? OFFSET ?"""
        }
        // Only join the bounded page back to the full rows and their cover hints.
        val table = if (mac) "media_remote" else "media_origins"
        val peer = if (mac) { args += slot; " AND slot=?" } else ""
        val query = "(SELECT id AS selected FROM ($page)) CROSS JOIN $table ON $table.id=selected$peer"
        return stats.copy(items=tileRows(mac,query,args,"stamp DESC,id",limit,0))
    }

    fun shelf(mac: Boolean, text: String, video: Boolean?, limit: Int, offset: Int = 0): MediaShelf {
        if (text.isBlank()) {
            // Keep bucket offsets and tile selection on one snapshot during background sync.
            fun page() = chronological(mac,video,limit.coerceIn(1,500),offset.coerceAtLeast(0))
            return if (db.isReadOnly || db.inTransaction()) page() else transaction { page() }
        }
        var query = if (mac) "media_remote WHERE slot=? AND (gone=0 OR saved IS NOT NULL)" else "media_origins WHERE gone=0"
        val args = mutableListOf<String>()
        if (mac) args.add(slot)
        val filter = RecallQuery(text)
        if (filter.after > 0 || filter.before < Long.MAX_VALUE) {
            query += " AND stamp>=? AND stamp<?"
            args.add(filter.after.toString())
            args.add(filter.before.toString())
        }
        query += PhotoPlan.captureFilter(filter,mac,pin,args)
        val kind = video?.let { if (it) "video" else "photo" } ?: filter.kind?.takeIf { it!="screenshot" }
        if (kind != null) { query += " AND kind=?"; args.add(kind) }
        for (word in filter.words) {
            query += " AND (instr(lower(name),?)>0"
            args.add(word)
            if (mac) {
                query += " OR id IN (SELECT id FROM media_terms WHERE slot=? AND instr(words,?)>0)"
                args.add(slot)
                args.add(word)
            } else if (!pin.isNullOrBlank()) {
                query += " OR seq IN (" + PhotoPlan.captureHits(word,pin,args) + ")"
            }
            if (word.any(Char::isDigit)) {
                query += " OR instr(date(stamp/1000,'unixepoch','localtime'),?)>0"
                args.add(word)
            }
            query += ")"
        }
        val counts = if (mac) counts() else MediaCounts()
        val stats = db.rawQuery("SELECT count(*),sum(kind='video'),sum(max(size,0)) FROM " + query,args.toTypedArray()).use {
            it.moveToFirst()
            MediaShelf(count=it.getInt(0),videos=it.getInt(1),bytes=it.getLong(2),saved=counts.saved,
                pending=counts.pending,bulk=counts.bulk)
        }
        return stats.copy(items=tileRows(mac,query,args,"stamp DESC,id",limit,offset))
    }

    fun ranked(text: String, mac: Boolean, video: Boolean?, limit: Int, offset: Int, hints: PhotoHints, cloud: PhotoAnswer): MediaShelf {
        val filter = RecallQuery(text)
        val plan = PhotoPlan.build(filter,mac,video,slot,pin,hints,cloud)
            ?: return shelf(mac,text,video,limit,offset)
        val total = count("SELECT count(*) FROM "+plan.from,*plan.args.toTypedArray())
        val rows = if (total==0) emptyList() else tileRows(mac,plan.from,plan.args,"score DESC,stamp DESC,id",limit,offset)
        return MediaShelf(items=rows,count=total)
    }

    fun tile(id: String): MediaTile? = tileRows(true,
        "media_remote WHERE slot=? AND id=? AND (gone=0 OR saved IS NOT NULL)",
        listOf(slot,id),"id",1,0).firstOrNull()

    private fun tileRows(mac: Boolean,query: String,args: List<String>,order: String,limit: Int,offset: Int): List<MediaTile> {
        val fields = if (mac) "NULL,saved,image,wanted,offset,preview,album,detail" else "uri,NULL,NULL,0,0,0,NULL,NULL"
        // Resolve one indexed hint per visible tile, never for the whole day's timeline.
        val criteria = if (mac) "c.slot=media_remote.slot AND c.id=media_remote.id" else "c.slot='' AND c.id=media_origins.id"
        val hint = ",(SELECT c.score||c.shape FROM media_covers c WHERE " + criteria + ")"
        val rows = db.rawQuery("SELECT id,name,kind,size,stamp,seq,gone," + fields + hint + " FROM " + query +
            " ORDER BY "+order+" LIMIT ? OFFSET ?",(args + listOf(limit.coerceIn(1,500).toString(),offset.coerceAtLeast(0).toString())).toTypedArray()).use {
            buildList { while (it.moveToNext()) add(MediaTile(
                it.entry().copy(image=if (it.isNull(9)) null else it.getBlob(9),album=it.getString(13),detail=it.getString(14),
                    cover=it.getString(15)?.firstOrNull()?.digitToIntOrNull(),shape=it.getString(15)?.drop(1)),
                if (it.isNull(7)) null else Uri.parse(it.getString(7)),if (it.isNull(8)) null else Uri.parse(it.getString(8)),
                it.getInt(10),it.getLong(11),it.getInt(12))) }
        }
        return rows
    }

    private fun bulk() = count("SELECT count(*) FROM media_bulk WHERE slot=?",slot) != 0
    fun requestAll(enable: Boolean) = transaction {
        if (enable) {
            db.execSQL("INSERT OR IGNORE INTO media_bulk VALUES(?)",arrayOf(slot))
            db.execSQL("UPDATE media_remote SET wanted=1 WHERE slot=? AND gone=0 AND saved IS NULL AND wanted<=0",arrayOf(slot))
        } else {
            db.delete("media_bulk","slot=?",arrayOf(slot))
            db.execSQL("UPDATE media_remote SET wanted=0 WHERE slot=? AND wanted=1",arrayOf(slot))
        }
    }
    fun request(id: String, preview: Boolean = false, cancel: Boolean = false) {
        val what = if (preview) "preview=1" else if (cancel) "wanted=0" else "wanted=2"
        val test = if (preview) " AND image IS NULL AND preview=0" else ""
        db.execSQL("UPDATE media_remote SET " + what + " WHERE slot=? AND id=? AND gone=0 AND saved IS NULL" + test,arrayOf(slot,id))
    }
    fun requests(): List<MediaDemand> = buildList {
        val base = "SELECT id,name,kind,size,stamp,seq,gone,offset FROM media_remote WHERE slot=? AND gone=0 AND saved IS NULL AND "
        db.rawQuery(base + "wanted>0 ORDER BY wanted DESC,offset DESC,stamp DESC,id LIMIT 4",arrayOf(slot)).use {
            while (it.moveToNext()) add(MediaDemand(it.entry(),it.getLong(7)))
        }
        db.rawQuery(base + "preview=1 ORDER BY stamp DESC LIMIT 16",arrayOf(slot)).use {
            while (it.moveToNext()) add(MediaDemand(it.entry(),-1))
        }
    }
    fun progress(id: String, offset: Long, size: Long) =
        db.execSQL("UPDATE media_remote SET offset=?,size=? WHERE slot=? AND id=? AND gone=0",arrayOf<Any>(offset,size,slot,id))
    fun finished(id: String, uri: Uri) =
        db.execSQL("UPDATE media_remote SET wanted=0,saved=?,offset=size,preview=0 WHERE slot=? AND id=? AND gone=0",arrayOf(uri.toString(),slot,id))
    fun preview(id: String, image: ByteArray?) =
        db.execSQL("UPDATE media_remote SET preview=-1,image=? WHERE slot=? AND id=? AND gone=0",arrayOf(image,slot,id))
    fun unavailable(id: String) = db.execSQL("UPDATE media_remote SET wanted=-1 WHERE slot=? AND id=? AND gone=0",arrayOf(slot,id))

    fun clear() = transaction<Unit> {
        for (table in listOf("media_deliveries","media_remote","media_bulk","media_terms","media_covers")) db.delete(table,"slot=?",arrayOf(slot))
        db.delete("media_covers","slot=''",null)
        db.delete("media_terms","slot=''",null)
        db.delete("media_origins",null,null)
    }

    companion object {
        private const val REDACT = """image=NULL,album=NULL,detail=NULL,preview=0,wanted=0,
            offset=CASE WHEN saved IS NULL THEN 0 ELSE offset END,
            name=CASE WHEN saved IS NOT NULL THEN name WHEN kind='video' THEN 'Unavailable.mp4' ELSE 'Unavailable.jpg' END,
            stamp=CASE WHEN saved IS NULL THEN 0 ELSE stamp END,
            size=CASE WHEN saved IS NULL THEN 1 ELSE size END,
            shot=CASE WHEN saved IS NULL THEN 0 ELSE shot END"""

        fun scrubWithdrawals(db: SQLiteDatabase) {
            // Older builds removed visibility and tags but could leave the
            // display name or thumbnail on disk until the next cache trim.
            db.execSQL("UPDATE media_remote SET "+REDACT+" WHERE gone=1")
        }

        const val PAGE_SIZE = 512
        const val PAGE_LIMIT = 1_048_576
        private const val BUCKET = 2_764_800_000L // 32 days, independent of the device time zone.
        fun encode(rows: List<MediaEntry>): ByteArray {
            val items = JSONArray()
            rows.forEach { require(it.valid()); items.put(it.json()) }
            return JSONObject().put("version",1).put("items",items).toString().toByteArray()
        }
        fun decode(raw: ByteArray): List<MediaEntry> {
            require(raw.size <= PAGE_LIMIT)
            val page = JSONObject(String(raw,Charsets.UTF_8))
            require(page.getInt("version") == 1)
            val items = page.getJSONArray("items")
            require(items.length() in 1..PAGE_SIZE)
            return List(items.length()) { MediaEntry.read(items.getJSONObject(it)) }
                .also { entries -> require(entries.map { it.id }.toSet().size == entries.size) }
        }
        fun installCovers(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS media_covers(slot TEXT NOT NULL,id TEXT NOT NULL,
                score INTEGER NOT NULL CHECK(score BETWEEN 0 AND 3),
                shape TEXT NOT NULL CHECK(shape IN ('wide','square','tall')),PRIMARY KEY(slot,id)) WITHOUT ROWID""")
        }

        /** The ordering index excludes metadata and image blobs. Explicitly remove the old
         * index entry on reissue: SQLite REPLACE need not fire a DELETE trigger on the origin. */
        fun installGallery(db: SQLiteDatabase) {
            if (db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='media_totals'",null)
                    .use { it.moveToFirst() }) return
            db.execSQL("""CREATE TABLE media_gallery(source TEXT NOT NULL,id TEXT NOT NULL,stamp INTEGER NOT NULL,
                kind TEXT NOT NULL,shot INTEGER NOT NULL,bytes INTEGER NOT NULL,pending INTEGER NOT NULL,
                saved INTEGER NOT NULL,PRIMARY KEY(source,id)) WITHOUT ROWID""")
            db.execSQL("""CREATE TABLE media_totals(source TEXT NOT NULL,bucket INTEGER NOT NULL,kind TEXT NOT NULL,
                shot INTEGER NOT NULL,n INTEGER NOT NULL,bytes INTEGER NOT NULL,pending INTEGER NOT NULL,
                saved INTEGER NOT NULL,PRIMARY KEY(source,bucket,kind,shot)) WITHOUT ROWID""")
            for (mac in listOf(false,true)) {
                val table = if (mac) "media_remote" else "media_origins"
                val source = if (mac) "'m'||NEW.slot" else "''"
                val visible = if (mac) "(gone=0 OR saved IS NOT NULL)" else "gone=0"
                // Kept withdrawals count towards sync, but only live screenshots qualify for the cap.
                val fields = if (mac) """'m'||slot,id,stamp,kind,CASE WHEN shot=1 AND gone<>0 THEN 2 ELSE shot END,
                    max(size,0),wanted>0,saved IS NOT NULL""" else "'',id,stamp,kind,0,max(size,0),0,0"
                db.execSQL("INSERT INTO media_gallery SELECT "+fields+" FROM "+table+" WHERE "+visible)
                val remove = "DELETE FROM media_gallery WHERE source="+source+" AND id=NEW.id;"
                val add = "INSERT INTO media_gallery SELECT "+fields+" FROM "+table+
                    " WHERE rowid=NEW.rowid AND "+visible+";"
                db.execSQL("CREATE TRIGGER "+table+"_gallery_add AFTER INSERT ON "+table+" BEGIN "+remove+add+" END")
                db.execSQL("CREATE TRIGGER "+table+"_gallery_delete AFTER DELETE ON "+table+
                    " BEGIN "+remove.replace("NEW.","OLD.")+" END")
                val columns = "id,stamp,kind,size,gone"+if (mac) ",slot,shot,wanted,saved" else ""
                val changed = columns.split(',').joinToString(" OR ") { "NEW."+it+" IS NOT OLD."+it }
                db.execSQL("CREATE TRIGGER "+table+"_gallery_change AFTER UPDATE OF "+columns+" ON "+table+
                    " WHEN "+changed+" BEGIN "+remove.replace("NEW.","OLD.")+add+" END")
            }
            db.execSQL("CREATE INDEX media_order ON media_gallery(source,shot,stamp DESC,id,kind)")
            db.execSQL("""INSERT INTO media_totals SELECT source,stamp/$BUCKET,kind,shot,count(*),sum(bytes),
                sum(pending),sum(saved) FROM media_gallery GROUP BY source,stamp/$BUCKET,kind,shot""")
            val key = "source=NEW.source AND bucket=NEW.stamp/$BUCKET AND kind=NEW.kind AND shot=NEW.shot"
            // A surrounding INSERT OR REPLACE overrides a trigger's OR IGNORE. Test existence explicitly.
            db.execSQL("""CREATE TRIGGER gallery_add AFTER INSERT ON media_gallery BEGIN
                INSERT INTO media_totals SELECT NEW.source,NEW.stamp/$BUCKET,NEW.kind,NEW.shot,0,0,0,0
                    WHERE NOT EXISTS(SELECT 1 FROM media_totals WHERE $key);
                UPDATE media_totals SET n=n+1,bytes=bytes+NEW.bytes,pending=pending+NEW.pending,
                    saved=saved+NEW.saved WHERE $key; END""")
            val old = key.replace("NEW.","OLD.")
            db.execSQL("""CREATE TRIGGER gallery_remove AFTER DELETE ON media_gallery BEGIN
                UPDATE media_totals SET n=n-1,bytes=bytes-OLD.bytes,pending=pending-OLD.pending,
                    saved=saved-OLD.saved WHERE $old;
                DELETE FROM media_totals WHERE $old AND n=0; END""")
        }

        fun create(db: SQLiteDatabase) {
            installCovers(db)
            db.execSQL("""CREATE TABLE IF NOT EXISTS media_origins(
                seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT NOT NULL UNIQUE,uri TEXT NOT NULL,
                name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,stamp INTEGER NOT NULL,
                gone INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_recent ON media_origins(gone DESC,stamp DESC,id)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS media_deliveries(slot TEXT NOT NULL,id TEXT NOT NULL,
                seq INTEGER NOT NULL,page TEXT NOT NULL,PRIMARY KEY(slot,id))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_pages ON media_deliveries(slot,page)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS media_remote(slot TEXT NOT NULL,id TEXT NOT NULL,seq INTEGER NOT NULL,
                name TEXT NOT NULL,kind TEXT NOT NULL,size INTEGER NOT NULL,stamp INTEGER NOT NULL,gone INTEGER NOT NULL,
                image BLOB,preview INTEGER NOT NULL DEFAULT 0,wanted INTEGER NOT NULL DEFAULT 0,offset INTEGER NOT NULL DEFAULT 0,
                saved TEXT,album TEXT,detail TEXT,shot INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(slot,id))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_albums ON media_remote(slot,gone,stamp DESC,id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_demand ON media_remote(slot,wanted,stamp DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_previews ON media_remote(slot,preview)")
            db.execSQL("CREATE TABLE IF NOT EXISTS media_bulk(slot TEXT PRIMARY KEY)")
            db.execSQL("CREATE TABLE IF NOT EXISTS media_terms(slot TEXT NOT NULL,id TEXT NOT NULL,words TEXT NOT NULL,PRIMARY KEY(slot,id))")
            PhotoPlan.install(db)
            installGallery(db)
        }
    }
}
