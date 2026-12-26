package dev.dheeraj.pocket.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import dev.dheeraj.pocket.R
import java.io.File
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The small, generic vocabulary is bundled once. No model runs while typing. */
internal class PhotoHints(private val aliases: Map<String,List<String>>) {
    constructor(app: Context): this(read(app))
    fun alternatives(word: String): List<String> = buildList {
        addAll(aliases[word].orEmpty())
        if (word.length>=5 && word.endsWith("s")) add(word.dropLast(1))
        if (isEmpty() && word.length>=5) {
            aliases.keys.firstOrNull { it.first()==word.first() && RecallQuery.oneEdit(word,it) }?.let { add(it) }
        }
    }.distinct().filter { it!=word }.take(6)

    companion object {
        private fun read(app: Context): Map<String,List<String>> {
            val raw=JSONObject(app.resources.openRawResource(R.raw.photo_aliases).bufferedReader().use { it.readText() })
            val output=mutableMapOf<String,MutableSet<String>>()
            for (label in raw.keys()) {
                val names=RecallQuery.fold(label).split(" ")
                val variants=RecallQuery.fold(raw.getString(label)).split(" ")
                for (term in names) output.getOrPut(term) { linkedSetOf() }.addAll(variants)
                for (term in variants) output.getOrPut(term) { linkedSetOf() }.addAll(names)
            }
            for (month in Month.entries) {
                val full=month.getDisplayName(TextStyle.FULL,Locale.ENGLISH).lowercase(Locale.ROOT)
                val brief=month.getDisplayName(TextStyle.SHORT,Locale.ENGLISH).lowercase(Locale.ROOT)
                output.getOrPut(brief) { linkedSetOf() }.add(full)
            }
            return output.mapValues { it.value.toList() }
        }
    }
}

internal data class PhotoAnswer(val matches: List<String> = emptyList(),val terms: List<String> = emptyList(),
                               val via: String = "local")

/** One authenticated request per explicit tap. Responses from a previous link,
 * a cancelled query or a different gallery are never merged into local results. */
internal class AssistedPhotos(private val app: Context,private val link: ()->RelayLink?,private val allowed: ()->Boolean) {
    private val gate=Mutex()
    suspend fun find(query: String,mac: Boolean): PhotoAnswer = gate.withLock {
        val peer=link() ?: return@withLock PhotoAnswer()
        val text=query.trim().take(180)
        if (text.length<2 || !allowed()) return@withLock PhotoAnswer()
        val job=currentCoroutineContext().job
        val check = {
            job.ensureActive()
            if (link()?.slot!=peer.slot || !allowed()) throw SyncFailure(SyncIssue.Internet)
        }
        try {
            val file=File(File(File(app.noBackupFilesDir,"ready"),peer.slot),"index")
            if (file.length() !in 29L..1048576L) return@withLock PhotoAnswer()
            val bundle=ReadyBundle.open(AtomicFile(file).readFully(),peer)
            if (!bundle.enabled) return@withLock PhotoAnswer()
            val box=AzureMailbox(peer,check).open()
            val id=token()
            val msg=JSONObject().put("text",text).put("mac",mac).put("id",id)
                .put("when",System.currentTimeMillis()/1000L).toString().toByteArray()
            val sealed=RelayPacket.seal(msg,bundle.key,"photo/1/query/"+peer.slot)
            box.remove("photo/query")
            box.remove("photo/answer")
            box.put("photo/query",sealed,unique=true)
            for (attempt in 0..18) {
                delay(if (attempt<3) 1250 else 3000)
                check()
                val packet=box.get("photo/answer",16384) ?: continue
                val body=JSONObject(String(RelayPacket.open(packet,bundle.key,"photo/1/answer/"+peer.slot),Charsets.UTF_8))
                if (body.getString("id")!=id) continue
                val ids=body.getJSONArray("matches")
                val tags=body.getJSONArray("terms")
                val via=body.getString("via")
                require(ids.length()<=120 && tags.length()<=10 && via in setOf("sonnet","index","cache"))
                val matches=List(ids.length()) { ids.getString(it) }.distinct().filter(MediaEntry.key::matches)
                val words=List(tags.length()) { tags.getString(it) }.map(RecallQuery::fold)
                    .filter { it.length in 2..42 && ' ' !in it }
                check()
                runCatching { box.remove("photo/answer") }
                return@withLock PhotoAnswer(matches,words,via)
            }
            PhotoAnswer()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { PhotoAnswer() }
    }
}

/** SQLite's full-text index and its base-table writes share a transaction.
 * Use one row per origin and load image blobs only for the final visible page. */
internal data class PhotoPlan(val from: String, val args: List<String>) {
    companion object {
        private val month = Month.entries.joinToString(" ") {
            "WHEN '"+it.value.toString().padStart(2,'0')+"' THEN '"+
                it.getDisplayName(TextStyle.FULL,Locale.ENGLISH)+"'"
        }
        private fun fields(source: String,words: String): String {
            val date="datetime("+source+".stamp/1000,'unixepoch','localtime')"
            return source+".name,coalesce("+words+",''),CASE WHEN "+source+".stamp>0 THEN "+
                "date("+date+")||' '||CASE strftime('%m',"+date+") "+month+" END ELSE '' END"
        }

        fun install(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS media_screens ON media_remote(slot,shot,gone,stamp DESC,id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS media_inline ON media_remote(slot,stamp DESC,id) WHERE image IS NOT NULL")
            for ((table,fts) in listOf("media_remote" to "remote_fts","media_origins" to "local_fts")) {
                val exists=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",arrayOf(fts)).use { it.moveToFirst() }
                if (exists) continue
                val remote=table=="media_remote"
                db.execSQL("CREATE VIRTUAL TABLE "+fts+" USING fts4(name,terms,taken,tokenize=unicode61)")
                val words=if (remote) "t.words" else "''"
                val join=if (remote) " LEFT JOIN media_terms t ON t.slot=o.slot AND t.id=o.id" else ""
                db.execSQL("INSERT INTO "+fts+"(docid,name,terms,taken) SELECT o.rowid,"+
                    fields("o",words)+" FROM "+table+" o"+join+" WHERE o.gone=0")
                if (!remote) {
                    db.execSQL("""CREATE TRIGGER local_fts_replace BEFORE INSERT ON media_origins BEGIN
                        DELETE FROM local_fts WHERE docid=(SELECT seq FROM media_origins WHERE id=NEW.id); END""")
                }
                db.execSQL("CREATE TRIGGER "+fts+"_add AFTER INSERT ON "+table+" WHEN NEW.gone=0 BEGIN "+
                    "INSERT INTO "+fts+"(docid,name,terms,taken) VALUES(NEW.rowid,"+fields("NEW","''")+"); END")
                db.execSQL("CREATE TRIGGER "+fts+"_remove AFTER DELETE ON "+table+
                    " BEGIN DELETE FROM "+fts+" WHERE docid=OLD.rowid; END")
            }
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS local_fts_terms AFTER INSERT ON media_terms WHEN NEW.slot='' BEGIN
                 UPDATE local_fts SET terms=NEW.words WHERE docid=(SELECT seq FROM media_origins
                     WHERE id=NEW.id AND gone=0); END""")
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS remote_fts_terms AFTER INSERT ON media_terms WHEN NEW.slot<>'' BEGIN
                 UPDATE remote_fts SET terms=NEW.words WHERE docid=(SELECT rowid FROM media_remote
                     WHERE slot=NEW.slot AND id=NEW.id AND gone=0); END""")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS remote_fts_state AFTER UPDATE OF gone ON media_remote "+
                "WHEN NEW.gone!=OLD.gone BEGIN DELETE FROM remote_fts WHERE docid=OLD.rowid; "+
                "INSERT INTO remote_fts(docid,name,terms,taken) SELECT NEW.rowid,"+fields("NEW","''")+" WHERE NEW.gone=0; END")
        }

        private val filler=setOf("maybe","something","remember","like","think","picture","pictures","pics",
            "please","around","looking","some","had","image","images","whichever","one","either")

        /** Start with matching documents, then look up a live phone row by its
         * stamped content. Keep the pairing's text out of the shared local FTS. */
        fun captureHits(word: String,pin: String,args: MutableList<String>,exactTitle: String? = null): String {
            val score = if (exactTitle != null) {
                args += word
                args += exactTitle
                """,CASE WHEN c.topic=? COLLATE NOCASE THEN 18
                    WHEN capture_words.title=? COLLATE NOCASE THEN 16 ELSE 12 END AS weight"""
            } else ""
            // Only topics use typeahead. A prefix of an unrelated OCR word
            // (e.g. "musician" for "music") is weak evidence for a photo.
            args += "topic:$word* OR \"$word\""
            args += pin
            return """SELECT o.seq AS hit$score FROM capture_words
                CROSS JOIN capture_index c ON c.id=capture_words.docid
                CROSS JOIN stamps s ON s.hash=c.hash
                CROSS JOIN media_origins o ON o.uri=s.uri AND o.size=s.bytes AND o.gone=0
                WHERE capture_words MATCH ? AND c.pin=? AND s.bytes>0
                AND o.kind=CASE WHEN c.kind='video' THEN 'video' ELSE 'photo' END"""
        }

        fun captureFilter(filter: RecallQuery,mac: Boolean,pin: String?,args: MutableList<String>): String {
            val screens = filter.kind=="screenshot"
            if (!screens && filter.words.singleOrNull()!="people") return ""
            var shot = if (mac) "shot=1" else "lower(name) LIKE 'screenshot%'"
            if (!mac && !pin.isNullOrBlank()) {
                args += pin
                shot += """ OR EXISTS(SELECT 1 FROM stamps s
                    CROSS JOIN capture_index c ON c.hash=s.hash AND c.pin=?
                    WHERE s.uri=media_origins.uri AND s.bytes=media_origins.size AND s.bytes>0
                    AND media_origins.kind='photo' AND c.kind='screenshot')"""
            }
            // Old visual tags can outlive an updated capture. Keep them out of
            // People, while explicit screenshot searches can still match OCR.
            return if (screens) " AND ($shot)" else " AND (kind='video' OR NOT ($shot))"
        }

        fun build(filter: RecallQuery,mac: Boolean,video: Boolean?,slot: String,pin: String?,
                  hints: PhotoHints,cloud: PhotoAnswer): PhotoPlan? {
            val words=filter.words.filter { it !in filler && it.length in 1..48 }.take(9)
            if (words.isEmpty() && cloud.matches.isEmpty()) return null
            val table=if (mac) "media_remote" else "media_origins"
            val fts=if (mac) "remote_fts" else "local_fts"
            val args=mutableListOf<String>()
            val votes=mutableListOf<String>()
            fun include(keys: List<String>,points: Int) {
                if (keys.isEmpty()) return
                // Only normalized tokens can enter an FTS expression.
                val tokens=keys.map(RecallQuery::fold).filter { it.isNotBlank() && ' ' !in it }.distinct()
                if (tokens.isEmpty()) return
                votes+="SELECT docid AS hit,"+points+" AS weight FROM "+fts+" WHERE "+fts+" MATCH ?"
                args+=tokens.joinToString(" OR ",transform=RecallQuery::term)
            }
            for (word in words) {
                include(listOf(word),12)
                include(hints.alternatives(word),4)
                if (!mac && !pin.isNullOrBlank()) votes+=captureHits(word,pin,args,filter.exact)
            }
            include(cloud.terms,3)
            if (cloud.matches.isNotEmpty()) {
                val remote=if (mac) " AND slot=?" else ""
                votes+="SELECT rowid AS hit,10 AS weight FROM "+table+" WHERE id IN ("+
                    cloud.matches.joinToString(",") { "?" }+")"+remote
                args.addAll(cloud.matches)
                if (mac) args+=slot
            }
            if (votes.isEmpty()) return null
            // Drive lookups from the ranked IDs. Otherwise SQLite can walk every
            // live origin in date order even when a term has just one hit.
            var from="(SELECT hit,sum(weight) AS score FROM ("+
                votes.joinToString(" UNION ALL ")+") GROUP BY hit) ranks CROSS JOIN "+table+" ON "+table+".rowid=hit WHERE gone=0"
            if (mac) { from+=" AND slot=?"; args+=slot }
            if (filter.after>0 || filter.before<Long.MAX_VALUE) {
                from+=" AND stamp>=? AND stamp<?"
                args+=filter.after.toString()
                args+=filter.before.toString()
            }
            from+=captureFilter(filter,mac,pin,args)
            val kind=video?.let { if (it) "video" else "photo" } ?: filter.kind?.takeIf { it!="screenshot" }
            if (kind!=null) { from+=" AND kind=?";args+=kind }
            return PhotoPlan(from,args)
        }
    }
}
