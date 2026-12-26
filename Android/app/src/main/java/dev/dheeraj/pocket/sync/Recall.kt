package dev.dheeraj.pocket.sync

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.security.MessageDigest
import java.text.Normalizer
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal class RecallQuery(
    text: String, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault(),
) {
    var kind: String? = null
        private set
    var after = 0L
        private set
    var before = Long.MAX_VALUE
        private set
    var starred = false
        private set
    val words: List<String>
    val exact: String
    val matches: List<String>
    val loose: String

    private val ignored = setOf("show","me","at","by","that","my","the","i","a","an","of","with","from","for","did","was","how",
        "much","where","what","when","is","in","on","and","find","saw","saved","about","please","to","it")
    init {
        var query = text.take(200).trim().lowercase(Locale.ROOT)
        fun remove(phrase: String): Boolean {
            val pattern = Regex("(?<![\\p{L}\\d])" + Regex.escape(phrase) + "(?![\\p{L}\\d])")
            if (!pattern.containsMatchIn(query)) return false
            query = query.replace(pattern," ")
            return true
        }
        fun dateRange(start: LocalDate, end: LocalDate) {
            after = start.atStartOfDay(zone).toInstant().toEpochMilli()
            before = end.atStartOfDay(zone).toInstant().toEpochMilli()
        }
        val week = today.minusDays(today.dayOfWeek.value.toLong() - 1)
        when {
            remove("yesterday") -> dateRange(today.minusDays(1),today)
            remove("today") -> dateRange(today,today.plusDays(1))
            remove("last week") -> dateRange(week.minusWeeks(1),week)
            remove("this week") -> dateRange(week,week.plusWeeks(1))
            remove("last month") -> dateRange(today.withDayOfMonth(1).minusMonths(1),today.withDayOfMonth(1))
            remove("this month") -> dateRange(today.withDayOfMonth(1),today.withDayOfMonth(1).plusMonths(1))
        }
        starred = remove("starred") || remove("favorites") || remove("favourites")
        kind = when {
            remove("videos") || remove("video") || remove("recording") || remove("recordings") -> "video"
            remove("screenshots") || remove("screenshot") -> "screenshot"
            remove("photos") || remove("photo") -> "photo"
            else -> null
        }
        exact = fold(query)
        val parts = exact.split(' ').filter(String::isNotBlank)
        words = parts.filterNot { it in ignored }.ifEmpty { parts }.distinct().take(10)
        matches = words.map { word ->
            val alternate = synonyms[word]
            if (alternate == null) term(word) else term(word) + " OR " + term(alternate)
        }
        loose = words.joinToString(" OR ") { term(if (it.length >= 5) it.take(3) else it) }
    }

    fun score(title: String, topic: String, preview: String, close: Boolean): Int {
        val foldedTitle = fold(title)
        val foldedTopic = fold(topic)
        val sample = fold(preview)
        val pieces = if (close) (foldedTitle + " " + foldedTopic + " " + sample).split(' ') else emptyList()
        var value = if (exact.isNotEmpty() && exact in foldedTitle) 15 else 0
        for (word in words) {
            val alternatives = listOfNotNull(word,synonyms[word])
            value += when {
                alternatives.any { it in foldedTitle } -> 9
                alternatives.any { it in foldedTopic } -> 7
                alternatives.any { it in sample } -> 4
                close && word.length >= 5 && pieces.any { oneEdit(word,it) } -> 2
                close -> return -1
                else -> 1
            }
        }
        return value
    }

    companion object {
        private val punctuation = Regex("[^\\p{L}\\p{N}]+")
        private val marks = Regex("\\p{M}+")
        private val commas = Regex("(?<=\\d),(?=\\d)")
        private val synonyms = mapOf("spent" to "paid","spend" to "paid","cost" to "total","bill" to "receipt",
            "bills" to "receipt","purchases" to "shopping","bought" to "purchase","ticket" to "travel","plane" to "flight",
            "airfare" to "flight","pnr" to "booking","chat" to "conversation","messages" to "conversation",
            "developer" to "code","bug" to "error","designs" to "design","restaurant" to "food","dining" to "food",
            "grey" to "gray","movie" to "video","movieclip" to "video","pics" to "photo","address" to "street",
            "lecture" to "study","notes" to "study","song" to "music","novel" to "book","invoice" to "receipt")

        fun fold(s: String): String {
            val decomposed = Normalizer.normalize(s.lowercase(Locale.ROOT),Normalizer.Form.NFKD)
            return punctuation.replace(marks.replace(commas.replace(decomposed,""),"")," ").trim()
        }
        // Quoting each single normalized token keeps FTS operators out of the user's input.
        fun term(word: String) = "\"" + word + "*\""

        /** Permit one substitution, insertion, deletion or adjacent transposition. */
        fun oneEdit(a: String,b: String): Boolean {
            if (kotlin.math.abs(a.length-b.length) > 1) return false
            val short = if (a.length <= b.length) a else b
            val long = if (a.length <= b.length) b else a
            var at = 0
            while (at < short.length && short[at] == long[at]) at++
            if (at == short.length) return true
            if (short.length < long.length) return short.substring(at) == long.substring(at+1)
            if (short.substring(at+1) == long.substring(at+1)) return true
            return at + 1 < short.length && short[at] == long[at+1] && short[at+1] == long[at] &&
                short.substring(at+2) == long.substring(at+2)
        }
    }
}

/** An amount can lose its currency glyph in OCR. Preserve the printed
 * digits and punctuation. Accept a plain number only beside a total label. */
internal object ReceiptValue {
    private val labelled = Regex("""(?i)\b(?:grand\s+total|(?:amount|balance)\s+(?:paid|due)|total(?:\s+(?:paid|due|amount))?|paid\s+in\s+full)\b[\s:=-]{0,8}((?:(?:[₹$€£¥]|INR|USD|GBP|EUR|JPY|Rs\.?)\s*)?\d{1,12}(?:[,.]\d{2,3}){0,6})(?![\d.,/%\-])""")
    fun find(body: String): String? = labelled.findAll(body.take(16_384)).take(6)
        .lastOrNull()?.groupValues?.get(1)?.trim()
}

internal data class RecallMatch(
    val hash: String, val title: String, val topic: String, val kind: String, val date: Long, val preview: String,
    val uri: Uri?, val mime: String?, val starred: Boolean, val score: Int, val time: Int? = null,
)
internal data class RecallShelf(val name: String, val count: Int, val covers: List<Uri>)
internal data class RecallResult(
    val items: List<RecallMatch> = emptyList(), val shelves: List<RecallShelf> = emptyList(),
    val count: Int = 0, val close: Boolean = false,
)
internal data class RecallDetail(val match: RecallMatch, val body: String, val related: List<RecallMatch>)

internal object RecallIndex {
    const val MAX_PAGE = 1_048_576

    // Older Sift versions treated an avatar or album cover as a portrait. Keep
    // the original OCR and revision until Sift sends a more specific topic.
    private val faceTags = listOf("person","people","portrait","portraits","human","face","faces","head","selfie")
    private val faceTerm = Regex("""(?i)(?<![\p{L}\p{N}])(${faceTags.joinToString("|")})(?![\p{L}\p{N}])""")
    private data class Labels(val title: String, val topic: String, val terms: String) {
        fun forScreen(): Labels {
            val group = if (topic.trim().equals("People",true)) "Screenshots" else topic
            val heading = if (title.trim().lowercase(Locale.ROOT) in faceTags) group else title
            return Labels(heading,group,faceTerm.replace(terms,""))
        }
    }

    /** Runs once in the ledger upgrade transaction. Only read label fields from
     * matching FTS rows, and close each cursor before updating the same index. */
    fun repairScreenLabels(db: SQLiteDatabase) {
        val expression = "topic:people OR " + faceTags.joinToString(" OR ") { "title:$it OR terms:$it" }
        var last = 0L
        while (true) {
            val batch = db.rawQuery("""SELECT w.docid,w.title,c.topic,w.terms FROM capture_words w
                CROSS JOIN capture_index c ON c.id=w.docid
                WHERE capture_words MATCH ? AND w.docid>CAST(? AS INTEGER) AND c.kind='screenshot'
                ORDER BY w.docid LIMIT 128""",arrayOf(expression,last.toString())).use { rows ->
                buildList {
                    while (rows.moveToNext()) add(rows.getLong(0) to Labels(rows.getString(1),rows.getString(2),rows.getString(3)))
                }
            }
            if (batch.isEmpty()) return
            for ((id,old) in batch) {
                val clean = old.forScreen()
                if (clean == old) continue
                if (clean.topic != old.topic) db.execSQL("UPDATE capture_index SET topic=? WHERE id=?",arrayOf<Any>(clean.topic,id))
                db.execSQL("UPDATE capture_words SET title=?,topic=?,terms=? WHERE docid=?",
                    arrayOf<Any>(clean.title,clean.topic,clean.terms,id))
            }
            last = batch.last().first
        }
    }

    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS capture_index(
            id INTEGER PRIMARY KEY, pin TEXT NOT NULL, hash TEXT NOT NULL, revision INTEGER NOT NULL, created INTEGER NOT NULL,
            topic TEXT NOT NULL, kind TEXT NOT NULL, starred INTEGER NOT NULL, clips TEXT NOT NULL, UNIQUE(pin,hash))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS catalog_order ON capture_index(pin,created DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS stamp_hash ON stamps(hash)")
        db.execSQL("CREATE INDEX IF NOT EXISTS topics ON capture_index(pin,topic,created DESC)")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS capture_words USING fts4(title,topic,terms,body,tokenize=unicode61,prefix='2,3,4')")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS forget_text AFTER DELETE ON capture_index
            BEGIN DELETE FROM capture_words WHERE docid=OLD.id; END""")
    }

    fun decode(bytes: ByteArray, path: String, link: RelayLink): Pair<String,JSONArray> {
        require(bytes.size in 30..MAX_PAGE && path.startsWith("i/"))
        val plain = RelayPacket.open(bytes,link.content,link.slot + "/" + path)
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(plain))
        require(path == "i/" + RelayPacket(link).id(hash))
        val page = JSONObject(String(plain,Charsets.UTF_8))
        require(page.getInt("version")==1)
        val items = page.getJSONArray("documents")
        require(items.length() in 1..18)
        return hash to items
    }

    fun ingest(db: SQLiteDatabase, pin: String, rows: JSONArray): Int {
        var added = 0
        db.beginTransaction()
        try {
            for (n in 0 until rows.length()) {
                val row = rows.getJSONObject(n)
                val hash = row.getString("hash")
                val version = row.getLong("revision")
                require(hash.length == 44 && Base64.getDecoder().decode(hash).size == 32 && version > 0)
                val args = arrayOf(pin,hash)
                val previous = db.rawQuery("SELECT revision FROM capture_index WHERE pin=? AND hash=?",args)
                    .use { if (it.moveToFirst()) it.getLong(0) else 0L }
                if (previous >= version) continue
                val kind = row.getString("kind")
                val body = row.getString("body").take(24_000)
                val terms = row.getJSONArray("terms")
                val clips = row.getJSONArray("clips")
                val tags = (0 until minOf(30,terms.length())).joinToString(" ") { terms.getString(it).take(150) }
                val labels = Labels(row.getString("title").take(160).replace('\n',' '),row.getString("topic").take(50),tags)
                val (title,topic,words) = if (kind=="screenshot") labels.forScreen() else labels
                val stamp = row.getLong("date")
                require(stamp in 0 until 4_102_444_800_000L && kind in listOf("screenshot","photo","video") && clips.length()<=32)
                db.delete("capture_index","pin=? AND hash=?",args)
                db.execSQL("""INSERT INTO capture_index(pin,hash,revision,created,topic,kind,starred,clips)
                    VALUES(?,?,?,?,?,?,?,?)""",arrayOf<Any>(pin,hash,version,stamp,topic,kind,if (row.getBoolean("starred")) 1 else 0,clips.toString()))
                val id = db.rawQuery("SELECT last_insert_rowid()",null).use { it.moveToFirst(); it.getLong(0) }
                val compactNumbers = Regex("""\d[\d,]{2,}\d""").findAll(body).take(50).map { it.value.replace(",","") }.joinToString(" ")
                val additional = listOf(words,kind,row.getString("colour").take(36),compactNumbers).joinToString(" ")
                db.execSQL("INSERT INTO capture_words(docid,title,topic,terms,body) VALUES(?,?,?,?,?)",
                    arrayOf<Any>(id,title,topic,additional,body))
                added++
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return added
    }

    fun count(db: SQLiteDatabase, pin: String): Int =
        db.rawQuery("SELECT count(*) FROM capture_index WHERE pin=?",arrayOf(pin)).use { it.moveToFirst(); it.getInt(0) }

    private val statusBar = Regex("""(?i)^\d{1,2}[:.]\d{2}\s*(?:am|pm|[a-z]{1,4}|[|•·]+)?$""")
    private val noise = Regex("""^[^a-zA-Z0-9]*[A-Za-z]{0,2}[ilI1|]{3,}[^a-zA-Z0-9]*$""")
    private val looseSpace = Regex("""\s+""")
    internal fun excerpt(title: String, body: String): String {
        val heading = title.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        val text = body.lineSequence().map { it.trim() }.filter { line ->
            line.isNotBlank() && !statusBar.matches(line) && !noise.matches(line) &&
                line.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit) != heading
        }.joinToString(" ")
        return looseSpace.replace(text," ").removePrefix(title).trim().take(240).takeIf { it.length >= 5 }.orEmpty()
    }

    private const val LINK = """COALESCE(r.uri,(SELECT s.uri FROM stamps s WHERE s.hash=c.hash AND r.direction IN (-1,0) ORDER BY s.rowid DESC LIMIT 1))"""
    private const val FROM = """ FROM capture_index c JOIN capture_words w ON w.docid=c.id
        LEFT JOIN receipts r ON r.pin=c.pin AND r.hash=c.hash """

    fun find(db: SQLiteDatabase,pin: String,text: String,topic: String? = null,limit: Int = 80): RecallResult {
        val query = RecallQuery(text)
        val where = StringBuilder(" WHERE c.pin=? AND c.created>=? AND c.created<?")
        val args = mutableListOf(pin,query.after.toString(),query.before.toString())
        if (topic != null) { where.append(" AND c.topic=?"); args += topic }
        if (query.kind != null) { where.append(" AND c.kind=?"); args += requireNotNull(query.kind) }
        if (query.starred) where.append(" AND c.starred=1")
        fun run(expression: String, close: Boolean): List<RecallMatch> {
            // Android sqlite builds differ on FTS4 enhanced parenthesis syntax.
            // Intersect indexed row IDs in SQL instead of embedding Boolean groups.
            val other = if (close) emptyList() else query.matches.drop(1)
            val condition = if (expression.isEmpty()) "" else " AND capture_words MATCH ?" +
                " AND c.id IN (SELECT docid FROM capture_words WHERE capture_words MATCH ?)".repeat(other.size)
            val params = if (expression.isEmpty()) args else args + expression + other
            val preview = if (expression.isEmpty()) "substr(w.body,1,145)" else "snippet(capture_words,'','',' … ',3,24)"
            val select = """SELECT c.hash,w.title,c.topic,c.kind,c.created,$preview,$LINK,r.mime,c.starred,c.clips,CASE WHEN c.topic='Receipts' THEN substr(w.body,1,6000) END
                $FROM $where $condition ORDER BY c.created DESC,c.id DESC LIMIT ?"""
            val scan = if (expression.isEmpty()) limit else maxOf(300,limit*2)
            val hits = db.rawQuery(select,(params + scan.toString()).toTypedArray()).use { cursor -> buildList {
                while (cursor.moveToNext()) {
                    val title = cursor.getString(1)
                    val group = cursor.getString(2)
                    val body = cursor.getString(5).orEmpty()
                    val paid = if (cursor.isNull(10)) null else ReceiptValue.find(cursor.getString(10))
                    val sample = if (paid != null && (query.words.isEmpty() || query.words.any {
                        it in setOf("paid","cost","spend","spent","total","bill","receipt","price","amount") || it.any(Char::isDigit)
                    })) "Total · " + paid else excerpt(title,body)
                    val score = if (expression.isEmpty()) 0 else query.score(title,group,sample,close)
                    if (score < 0) continue
                    val uri = cursor.getString(6)?.let(Uri::parse)
                    val kind = cursor.getString(3)
                    val moment = if (kind == "video" && query.words.isNotEmpty()) findMoment(cursor.getString(9),query) else null
                    add(RecallMatch(cursor.getString(0),title,group,kind,cursor.getLong(4),sample,uri,cursor.getString(7),
                        cursor.getInt(8) != 0,score,moment))
                }
            } }
            return hits.sortedByDescending { it.score }.take(limit)
        }
        var items = run(query.matches.firstOrNull().orEmpty(),false)
        val close = items.isEmpty() && query.words.any { it.length >= 5 }
        if (close) items = run(query.loose,true)
        val shelves = if (text.isBlank()) groups(db,pin) else emptyList()
        return RecallResult(items,shelves,count(db,pin),close && items.isNotEmpty())
    }

    private fun groups(db: SQLiteDatabase, pin: String): List<RecallShelf> {
        val topics = db.rawQuery("""SELECT topic,count(*) FROM capture_index WHERE pin=? AND topic != ''
            GROUP BY topic ORDER BY count(*) DESC,max(created) DESC LIMIT 16""",arrayOf(pin)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getInt(1)) }
        }
        return topics.map { (name,count) ->
            val covers = db.rawQuery("""SELECT $LINK FROM capture_index c LEFT JOIN receipts r ON r.pin=c.pin AND r.hash=c.hash
                WHERE c.pin=? AND c.topic=? ORDER BY c.created DESC LIMIT 6""",arrayOf(pin,name)).use { rows ->
                buildList { while (rows.moveToNext() && size < 2) rows.getString(0)?.let { add(Uri.parse(it)) } }
            }
            RecallShelf(name,count,covers)
        }
    }

    private fun findMoment(raw: String,query: RecallQuery): Int? {
        val clips = JSONArray(raw)
        var best = 0
        var time: Int? = null
        for (index in 0 until clips.length()) {
            val clip = clips.getJSONObject(index)
            val text = RecallQuery.fold(clip.optString("text"))
            val points = query.words.count { it in text }
            if (points > best) { best = points; time = clip.optInt("time").coerceAtLeast(0) }
        }
        return time
    }

    fun details(db: SQLiteDatabase,pin: String,item: RecallMatch): RecallDetail {
        val text = db.rawQuery("SELECT w.body $FROM WHERE c.pin=? AND c.hash=?",arrayOf(pin,item.hash)).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }
        val related = find(db,pin,"",item.topic,5).items.filter { it.hash != item.hash }.take(3)
        return RecallDetail(item,text,related)
    }
}
