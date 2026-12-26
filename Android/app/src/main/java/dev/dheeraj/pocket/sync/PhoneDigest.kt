package dev.dheeraj.pocket.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class PhoneCaption(val tags: String, val cover: Int, val shape: String)

/** Only a random job token, opaque origin IDs and freshly encoded thumbnails cross this boundary. */
internal object VisionPacket {
    const val COUNT = 24
    const val JPEG = 16 * 1024
    const val QUERY = "vision/query"
    const val ANSWER = "vision/answer"
    const val MAX_QUERY = 600_000
    const val MAX_ANSWER = 16_384
    const val LIFETIME = 48 * 60 * 60L
    private val words = Regex("""[\p{L}\p{N}]+(?: [\p{L}\p{N}]+)*""")

    fun query(slot: String, key: String, job: String, now: Long, previews: Map<String,ByteArray>): ByteArray {
        require(MediaEntry.key.matches(job) && previews.size in 1..COUNT)
        val items = JSONArray()
        for ((id, jpeg) in previews) {
            require(MediaEntry.key.matches(id) && jpeg.size in 4..JPEG &&
                jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte() && jpeg[2] == 0xff.toByte())
            items.put(JSONArray().put(id).put(Base64.getEncoder().encodeToString(jpeg)))
        }
        // Android's JSON writer escapes slashes, which are common in standard Base64.
        val body = JSONObject().put("id",job).put("when",now).put("items",items).toString()
            .replace("\\/","/").toByteArray()
        require(body.size <= MAX_QUERY - 28)
        return RelayPacket.seal(body,key,"vision/1/query/" + slot)
    }

    fun answer(packet: ByteArray, slot: String, key: String, job: String, pending: Set<String>): Map<String,PhoneCaption> {
        require(packet.size in 29..MAX_ANSWER && pending.size in 1..COUNT && MediaEntry.key.matches(job))
        val body = JSONObject(String(RelayPacket.open(packet,key,"vision/1/answer/" + slot),Charsets.UTF_8))
        require(body.get("id") == job)
        val rows = body.getJSONArray("results")
        require(rows.length() == pending.size)
        val result = mutableMapOf<String,PhoneCaption>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            require(row.length() == 4)
            val id = row.get(0) as String
            val shape = row.get(1) as String
            val score = row.get(2)
            val tags = row.get(3) as String
            require(id in pending && id !in result && MediaEntry.key.matches(id))
            require(shape == "wide" || shape == "tall" || shape == "square")
            require(score is Int && score in 0..3)
            require(tags.toByteArray().size in 1..280 && words.matches(tags))
            result[id] = PhoneCaption(tags,score,shape)
        }
        return result
    }
}

/** Called on the sync IO worker under SiftSync's gate. No image or Ready key is persisted here. */
internal class PhoneDigest(private val app: Context, private val db: SQLiteDatabase) {
    private val phone = PhoneMedia(app)
    private data class Job(val id: String, val created: Long, val revisions: Map<String,Long>,
                           val keyId: String, val limit: Int, val stage: String)

    private fun install() {
        db.execSQL("""CREATE TABLE IF NOT EXISTS phone_digest(slot TEXT PRIMARY KEY,job TEXT NOT NULL,
            created INTEGER NOT NULL,revisions TEXT NOT NULL,key_id TEXT NOT NULL,cap INTEGER NOT NULL,
            stage TEXT NOT NULL DEFAULT 'queued')""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS phone_digest_retry(seq INTEGER PRIMARY KEY,
            retry INTEGER NOT NULL,cap INTEGER NOT NULL)""")
    }

    private fun pending(slot: String): Job? = db.rawQuery(
        "SELECT job,created,revisions,key_id,cap,stage FROM phone_digest WHERE slot=?",arrayOf(slot)
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val ids = JSONObject(cursor.getString(2))
        Job(cursor.getString(0),cursor.getLong(1),ids.keys().asSequence().associateWith { ids.getLong(it) },
            cursor.getString(3),cursor.getInt(4),cursor.getString(5))
    }

    fun clear(storage: Storage?, peer: RelayLink?) {
        install()
        if (peer == null) db.delete("phone_digest",null,null)
        else db.delete("phone_digest","slot=?",arrayOf(peer.slot))
        db.delete("phone_digest_retry",null,null)
        if (storage != null && peer != null) {
            try { storage.remove(VisionPacket.QUERY) } finally { storage.remove(VisionPacket.ANSWER) }
        }
    }

    /** A true result asks for a future normal sync. Never poll, retry a PUT or start a second batch here. */
    fun exchange(storage: Storage, peer: RelayLink, key: String, limit: Int, check: () -> Unit): Boolean {
        check()
        install()
        val now = System.currentTimeMillis() / 1000L
        val cap = limit.coerceIn(0,100)
        val slot = peer.slot
        val keyId = token(digest(key))
        val old = pending(slot)
        if (old != null) {
            if (old.keyId != keyId || cap < old.limit || now - old.created !in 0 until VisionPacket.LIFETIME) {
                clear(storage,peer)
                return true
            }
            if (old.stage != "accepted" && !receive(storage,slot,key,old,check)) return true
            check()
            storage.remove(VisionPacket.QUERY)
            storage.remove(VisionPacket.ANSWER)
            db.delete("phone_digest","slot=? AND job=?",arrayOf(slot,old.id))
        }
        check()
        if (phone.access == MediaAccess.None) return false
        val batch = candidates(now,cap)
        if (batch.isEmpty()) return false
        val allowed = permittedPhotos(batch,cap)
        val previews = linkedMapOf<String,ByteArray>()
        val revisions = JSONObject()
        for (origin in batch) {
            check()
            val item = origin.item
            val jpeg = if (item.kind == "video" || origin.uri in allowed) {
                try { phone.preview(origin,288)?.let(::compact) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            } else null
            if (jpeg == null) {
                // Unsupported formats and older screenshots must not starve the rest of the library.
                db.execSQL("INSERT OR REPLACE INTO phone_digest_retry(seq,retry,cap) VALUES(?,?,?)",
                    arrayOf<Any>(item.seq,now + VisionPacket.LIFETIME,cap))
                continue
            }
            previews[item.id] = jpeg
            revisions.put(item.id,item.seq)
        }
        if (previews.isEmpty()) return batch.size == VisionPacket.COUNT
        check()
        val id = token()
        val request = VisionPacket.query(slot,key,id,now,previews)
        if (old == null) {
            // Also covers a previous offline opt-out, app reinstall or interrupted cleanup.
            storage.remove(VisionPacket.QUERY)
            storage.remove(VisionPacket.ANSWER)
        }
        check()
        db.execSQL("INSERT INTO phone_digest(slot,job,created,revisions,key_id,cap) VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(slot,id,now,revisions.toString(),keyId,cap))
        check()
        storage.put(VisionPacket.QUERY,request,unique=true)
        markSent(slot,id)
        return true
    }

    private fun receive(storage: Storage, slot: String, key: String, old: Job, check: () -> Unit): Boolean {
        val packet = try { storage.get(VisionPacket.ANSWER,VisionPacket.MAX_ANSWER) }
        catch (e: SyncFailure) {
            if (e.issue != SyncIssue.Invalid) throw e
            storage.remove(VisionPacket.ANSWER)
            return false
        }
        check()
        if (packet == null) {
            // A timeout can interrupt the app after Azure accepted the PUT. Probe only that ambiguous case.
            if (old.stage == "queued") {
                val exists = storage.read(VisionPacket.QUERY,VisionPacket.MAX_QUERY) { _,_ -> true }
                if (exists == true) markSent(slot,old.id)
                else db.delete("phone_digest","slot=? AND job=?",arrayOf(slot,old.id))
            }
            return false
        }
        val results = try { VisionPacket.answer(packet,slot,key,old.id,old.revisions.keys) }
        catch (_: Exception) {
            // A late answer for a cancelled job must never acknowledge the current one.
            storage.remove(VisionPacket.ANSWER)
            return false
        }
        check()
        accept(slot,old.id,results,check)
        return true
    }

    private fun markSent(slot: String, id: String) =
        db.execSQL("UPDATE phone_digest SET stage='sent' WHERE slot=? AND job=?",arrayOf(slot,id))

    internal fun candidates(now: Long, cap: Int): List<MediaOrigin> {
        db.delete("phone_digest_retry","retry<=? OR cap<>?",arrayOf(now.toString(),cap.toString()))
        return db.rawQuery("""SELECT o.id,o.name,o.kind,o.size,o.stamp,o.seq,o.uri FROM media_origins o
            WHERE o.gone=0 AND NOT EXISTS(SELECT 1 FROM media_terms t WHERE t.slot='' AND t.id=o.id)
            AND NOT EXISTS(SELECT 1 FROM phone_digest_retry r WHERE r.seq=o.seq)
            ORDER BY o.stamp DESC,o.id LIMIT ?""",arrayOf(VisionPacket.COUNT.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val item = MediaEntry(rows.getString(0),rows.getString(1),rows.getString(2),
                        rows.getLong(3),rows.getLong(4),rows.getLong(5))
                    if (item.valid()) add(MediaOrigin(item,Uri.parse(rows.getString(6))))
                }
            }
        }
    }

    /** Recheck the actual MediaStore folder so renamed files in Screenshots also obey the global cap. */
    private fun permittedPhotos(batch: List<MediaOrigin>, cap: Int): Set<Uri> {
        val photos = batch.filter { it.item.kind == "photo" }.associateBy { it.uri.lastPathSegment.orEmpty() }
        if (photos.isEmpty()) return emptySet()
        val folder = if (Build.VERSION.SDK_INT >= 29) "relative_path" else "_data"
        val where = "_id IN (" + photos.keys.joinToString(",") { "?" } + ")"
        val normal = mutableSetOf<Uri>()
        val shots = mutableMapOf<String,Uri>()
        val resolver = app.contentResolver
        resolver.query(PhoneMedia.pictures,arrayOf("_id",folder),where,photos.keys.toTypedArray(),null)?.use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                val origin = photos[id] ?: continue
                val path = rows.getString(1).orEmpty()
                if (ScreenshotFolder.isCaptureName(origin.item.name) || path.contains("screenshot",true))
                    shots[id] = origin.uri
                else normal.add(origin.uri)
            }
        }
        if (cap == 0 || shots.isEmpty()) return normal
        val names = ScreenshotFolder.screenNames
        val selection = "(" + folder + " LIKE '%screenshot%' OR " +
            names.joinToString(" OR ") { "_display_name LIKE ?" } + ")"
        resolver.query(PhoneMedia.pictures,arrayOf("_id"),selection,names.map { it + "%" }.toTypedArray(),
            "date_modified DESC, _id DESC")?.use { rows ->
            var left = cap
            while (left-- > 0 && rows.moveToNext()) shots[rows.getString(0)]?.let(normal::add)
        }
        return normal
    }

    /** Reissue the origin first, then let the terms trigger update its new full-text docid. */
    internal fun accept(slot: String, job: String, results: Map<String,PhoneCaption>, check: () -> Unit) {
        db.beginTransactionNonExclusive()
        try {
            val current = pending(slot) ?: return
            if (current.id != job || current.stage == "accepted") return
            for ((id,caption) in results) {
                val seq = current.revisions[id] ?: continue
                val live = db.rawQuery("SELECT 1 FROM media_origins WHERE id=? AND seq=? AND gone=0",
                    arrayOf(id,seq.toString())).use { it.moveToFirst() }
                if (!live) continue
                db.execSQL("""INSERT OR REPLACE INTO media_origins(id,uri,name,kind,size,stamp)
                    SELECT id,uri,name,kind,size,stamp FROM media_origins WHERE id=? AND seq=? AND gone=0""",
                    arrayOf<Any>(id,seq))
                db.execSQL("INSERT OR REPLACE INTO media_terms(slot,id,words) VALUES('',?,?)",arrayOf(id,caption.tags))
                db.execSQL("INSERT OR REPLACE INTO media_covers(slot,id,score,shape) VALUES('',?,?,?)",
                    arrayOf<Any>(id,caption.cover,caption.shape))
            }
            db.execSQL("UPDATE phone_digest SET stage='accepted' WHERE slot=? AND job=?",arrayOf(slot,job))
            check()
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun compact(bytes: ByteArray): ByteArray? {
        if (bytes.size <= VisionPacket.JPEG) return bytes
        // Recompress the already bounded preview, never decode the original again.
        val image = BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return null
        try {
            val longest = maxOf(image.width,image.height)
            val edge = minOf(longest,192)
            val small = Bitmap.createScaledBitmap(image,maxOf(1,image.width*edge/longest),
                maxOf(1,image.height*edge/longest),true)
            try {
                val out = ByteArrayOutputStream(VisionPacket.JPEG)
                if (!small.compress(Bitmap.CompressFormat.JPEG,52,out) || out.size() > VisionPacket.JPEG) return null
                return out.toByteArray()
            } finally { if (small !== image) small.recycle() }
        } finally { image.recycle() }
    }
}
