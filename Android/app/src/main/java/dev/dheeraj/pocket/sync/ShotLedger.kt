package dev.dheeraj.pocket.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import dev.dheeraj.pocket.PocketFile

/** Receipts, not a filesystem mirror. Removing one copy must not remove or recreate the other. */
internal class ShotLedger(context: Context, name: String = "sift-receipts.db") : SQLiteOpenHelper(context, name, null, 12) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE stamps(uri TEXT PRIMARY KEY, bytes INTEGER NOT NULL, modified INTEGER NOT NULL, hash TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE receipts(pin TEXT NOT NULL, hash TEXT NOT NULL, direction INTEGER NOT NULL,
            copied INTEGER NOT NULL, uri TEXT, name TEXT, mime TEXT, PRIMARY KEY(pin, hash))""")
        db.execSQL("CREATE INDEX recent ON receipts(pin,direction,copied DESC)")
        addQueue(db)
        RecallIndex.create(db)
        MediaCatalog.create(db)
        addCaptureLinks(db)
    }

    private fun addQueue(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS outbox(pin TEXT NOT NULL, hash TEXT NOT NULL, PRIMARY KEY(pin,hash))")
    }

    private fun addCaptureLinks(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS live_origin_uri ON media_origins(uri,size) WHERE gone=0")
        // Reconciliation replaces a withdrawn origin with a tombstone. Forget
        // its digest before the old URI disappears, even if it is later reused
        // by another file of the same size. A live metadata reissue keeps it.
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS retire_origin_stamp BEFORE INSERT ON media_origins
            WHEN NEW.gone=1 BEGIN DELETE FROM stamps WHERE uri=(
                SELECT uri FROM media_origins WHERE id=NEW.id AND gone=0); END""")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) addQueue(db)
        if (old < 3) RecallIndex.create(db)
        if (old < 5) MediaCatalog.create(db)
        else {
            if (old < 6) db.execSQL("ALTER TABLE media_remote ADD COLUMN album TEXT")
            if (old < 7) db.execSQL("ALTER TABLE media_remote ADD COLUMN detail TEXT")
            if (old < 8) {
                db.execSQL("ALTER TABLE media_remote ADD COLUMN shot INTEGER NOT NULL DEFAULT 0")
                val names = ScreenshotFolder.screenNames
                db.execSQL("UPDATE media_remote SET shot=1 WHERE "+names.joinToString(" OR ") {
                    "instr(lower(trim(name)),?)=1"
                }, names.toTypedArray())
                db.execSQL("DELETE FROM media_bulk")
                db.execSQL("UPDATE media_remote SET wanted=0 WHERE wanted=1")
            }
            if (old < 9) {
                MediaCatalog.installCovers(db)
                PhotoPlan.install(db)
            }
            if (old < 10) MediaCatalog.installGallery(db)
        }
        if (old < 11) {
            val tables = db.rawQuery("""SELECT name FROM sqlite_master WHERE type='table'
                AND name IN ('media_origins','stamps','capture_index','capture_words')""",null).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            if ("media_origins" in tables && "stamps" in tables) addCaptureLinks(db)
            if ("capture_index" in tables && "capture_words" in tables) RecallIndex.repairScreenLabels(db)
        }
        if (old < 12 && db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='media_remote'",null)
                .use { it.moveToFirst() }) MediaCatalog.scrubWithdrawals(db)
    }
    fun clearIndex(pin: String) {
        writableDatabase.delete("capture_index","pin=?",arrayOf(pin))
        writableDatabase.delete("outbox","pin=?",arrayOf(pin))
    }

    fun pending(pin: String): Set<String> =
        readableDatabase.rawQuery("SELECT hash FROM outbox WHERE pin=?", arrayOf(pin)).use { result ->
            buildSet { while (result.moveToNext()) add(result.getString(0)) }
        }

    fun queue(pin: String, hash: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO outbox(pin,hash) VALUES(?,?)", arrayOf(pin,hash))
    }

    fun unqueue(pin: String, hash: String) {
        writableDatabase.execSQL("DELETE FROM outbox WHERE pin=? AND hash=?",arrayOf(pin,hash))
    }

    fun confirm(pin: String,hash: String) {
        writableDatabase.execSQL("""INSERT OR IGNORE INTO receipts(pin,hash,direction,copied) VALUES(?,?,-1,?)""",
            arrayOf<Any>(pin,hash,System.currentTimeMillis()))
        unqueue(pin,hash)
    }

    fun cachedBatch(files: List<LocalShot>): Map<String,String> {
        if (files.isEmpty()) return emptyMap()
        require(files.size <= 256)
        val sources = files.associateBy { it.uri.toString() }
        val marks = sources.keys.joinToString(",") { "?" }
        return readableDatabase.rawQuery("SELECT uri,bytes,modified,hash FROM stamps WHERE uri IN (" + marks + ")",
            sources.keys.toTypedArray()).use { cursor -> buildMap {
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                val source = sources[key] ?: continue
                if (source.size > 0 && source.date > 0 && source.size == cursor.getLong(1) && source.date == cursor.getLong(2))
                    put(key,cursor.getString(3))
            }
        } }
    }

    /** Keep only origins that still belong to the selected source. An SAF tree
     * and MediaStore can name the same file with different URIs. Keeping the
     * old one after permission changes makes a correct search result unusable. */
    fun retainSources(files: List<LocalShot>) {
        if (files.isEmpty()) {
            writableDatabase.delete("stamps",null,null)
            return
        }
        val accessible = files.associateBy { it.uri.toString() }
        val expired = readableDatabase.rawQuery("SELECT uri,bytes,modified FROM stamps",null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0)
                    val source = accessible[key]
                    if (source == null || source.size != cursor.getLong(1) || source.date != cursor.getLong(2)) add(key)
                }
            }
        }
        for (batch in expired.chunked(256)) {
            val args = batch.joinToString(",") { "?" }
            writableDatabase.delete("stamps","uri IN (" + args + ")",batch.toTypedArray())
        }
    }

    fun invalidate(file: LocalShot) {
        writableDatabase.execSQL("DELETE FROM stamps WHERE uri=?", arrayOf(file.uri.toString()))
    }

    fun stamp(file: LocalShot, shot: Shot) {
        if (file.size > 0 && file.date > 0) writableDatabase.execSQL(
            "INSERT OR REPLACE INTO stamps(uri,bytes,modified,hash) VALUES(?,?,?,?)",
            arrayOf<Any>(file.uri.toString(), shot.bytes, file.date, shot.hash))
    }

    fun known(pin: String, hashes: Collection<String>): Set<String> {
        if (hashes.isEmpty()) return emptySet()
        require(hashes.size <= 256)
        val marks = hashes.joinToString(",") { "?" }
        return readableDatabase.rawQuery("SELECT hash FROM receipts WHERE pin=? AND hash IN (" + marks + ")",
            (listOf(pin) + hashes).toTypedArray()).use { rows -> buildSet {
                while (rows.moveToNext()) add(rows.getString(0))
            } }
    }

    fun note(pin: String, shot: Shot, direction: Int, uri: Uri? = null) {
        writableDatabase.execSQL("""INSERT OR IGNORE INTO receipts(pin,hash,direction,copied,uri,name,mime)
            VALUES(?,?,?,?,?,?,?)""", arrayOf<Any?>(pin, shot.hash, direction, System.currentTimeMillis(),
            uri?.toString(), if (uri != null) shot.name else null, shot.mime))
        unqueue(pin,shot.hash)
    }

    /** Positive receipts are the only starting point for a review. A saved original wins
     * over an old receipt, even if it belongs to a different catalogue or pairing. */
    fun legacyCopies(pin: String): List<dev.dheeraj.pocket.storage.CopyReceipt> =
        readableDatabase.rawQuery("""SELECT uri,name,mime,hash,copied FROM receipts
            WHERE pin=? AND direction=1 AND copied>0 AND uri IS NOT NULL AND name IS NOT NULL
            AND mime IS NOT NULL AND replace(uri,'/external_primary/','/external/') NOT IN (
                SELECT replace(saved,'/external_primary/','/external/') FROM media_remote WHERE saved IS NOT NULL
            )
            ORDER BY copied DESC,hash""", arrayOf(pin)).use { rows -> buildList {
            while (rows.moveToNext()) add(dev.dheeraj.pocket.storage.CopyReceipt(
                rows.getString(0), rows.getString(1), rows.getString(2), rows.getString(3), rows.getLong(4)))
        } }

    fun recent(pin: String, limit: Int = 80): List<PocketFile> =
        readableDatabase.rawQuery("SELECT uri,name,mime,copied FROM receipts WHERE pin=? AND direction=1 AND uri IS NOT NULL ORDER BY copied DESC LIMIT ?",
            arrayOf(pin,limit.coerceIn(1,500).toString())).use { rows -> buildList {
            while (rows.moveToNext()) add(PocketFile(Uri.parse(rows.getString(0)),displayName(rows.getString(1)),rows.getString(2),rows.getLong(3)))
        } }

    private fun displayName(name: String): String {
        val time = if (name.startsWith("Screenshot_Sift_")) {
            name.substringAfter("Screenshot_Sift_").substringBefore('_').toLongOrNull()
        } else runCatching {
            val raw = name.removePrefix("Screenshot Sift ").take(19)
            java.time.LocalDateTime.parse(raw,java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH.mm.ss"))
                .toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()
        if (time == null) return name
        val label = java.text.SimpleDateFormat("d MMM, HH.mm.ss",java.util.Locale.getDefault()).format(java.util.Date(time))
        return "Mac screenshot · " + label + "." + name.substringAfterLast('.')
    }

    fun totals(pin: String): Pair<Int, Int> = readableDatabase.rawQuery(
        "SELECT total(direction=-1), total(direction=1) FROM receipts WHERE pin=?", arrayOf(pin)
    ).use { row -> row.moveToFirst(); row.getInt(0) to row.getInt(1) }

    fun hide(uri: Uri) {
        writableDatabase.execSQL("UPDATE receipts SET uri=NULL,name=NULL WHERE uri=?", arrayOf(uri.toString()))
    }

    fun clearHistory() {
        writableDatabase.execSQL("UPDATE receipts SET uri=NULL,name=NULL WHERE uri IS NOT NULL")
    }
}
