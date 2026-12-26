package dev.dheeraj.pocket.sync

import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal enum class FileKind(val wire: String,val title: String) {
    Photo("photo","Passport photo"), Resume("resume","Résumé"), Transcript("transcript","Mark sheet"),
    Enrolment("enrolment","Enrolment proof"), Student("studentID","Student ID"),
    Certificate("certificate","Certificate"), Signature("signature","Signature"),
    Identity("identity","ID proof"), Document("other","Document");
    companion object {
        fun read(raw: String) = entries.single { it.wire == raw }
    }
}

private fun JSONArray.strings(limit: Int) = List(length().also { require(it<=limit) }) { getString(it) }
private val address = Regex("https://(?:forms\\.gle/[A-Za-z0-9_-]{6,90}|docs\\.google\\.com/forms/(?:u/[0-9]+/)?d/(?:e/)?[A-Za-z0-9_-]{8,180}/viewform)")
private val cardID = Regex("[a-f0-9]{64}")
private val formats = setOf("jpg","jpeg","heic","png","webp","pdf","doc","docx")
private val sources = setOf("Gmail","WhatsApp")

internal data class PhotoCollection(
    val id: String, val title: String, val reason: String, val layout: String, val keywords: List<String>,
) {
    companion object {
        private val phrase = Regex("""[\p{L}\p{M}\p{N}][\p{L}\p{M}\p{N} '’&-]*""")
        private val keyword = Regex("""[\p{L}][\p{L}\p{M}\p{N}-]{1,31}""")
        fun from(row: JSONObject): PhotoCollection {
            val id=row.getString("id")
            val title=row.getString("title")
            val reason=row.getString("reason")
            val layout=row.getString("layout")
            val keywords=row.getJSONArray("keywords").strings(6).distinct()
            require(cardID.matches(id) && layout in setOf("hero","pair","grid"))
            require(title.length in 3..96 && phrase.matches(title) && !Regex("""\d{5}""").containsMatchIn(title))
            require(reason in setOf("Mentioned in Gmail","Mentioned in WhatsApp"))
            require(keywords.isNotEmpty() && keywords.all { keyword.matches(it) &&
                title.contains(it,ignoreCase=true) })
            return PhotoCollection(id,title,reason,layout,keywords)
        }
    }
}

/** Only a verified phase code can select a local label. Never render a worker's free text. */
internal data class ReadyActivity(val phase: String, val at: Long) {
    val running get() = phase !in setOf("budget","cooldown","current","upcoming")
    val label get() = labels.getValue(phase)
    companion object {
        private val labels=mapOf(
            "connecting" to "Connecting to sources", "gmail" to "Reading Gmail", "whatsapp" to "Reading WhatsApp",
            "review" to "Checking requests", "forms" to "Checking form questions", "preparing" to "Preparing suggestions",
            "budget" to "Manual check limit reached", "upcoming" to "Scheduled check starts soon", "cooldown" to "Checked recently", "current" to "No check needed",
        )
        fun read(data: ByteArray,key: String,now: Long=System.currentTimeMillis()/1000): ReadyActivity? = runCatching {
            require(data.size in 29..1024)
            val row=JSONObject(String(RelayPacket.open(data,key,"ready/1/activity"),Charsets.UTF_8))
            val phase=row.getString("phase")
            val at=row.getLong("at")
            require(row.getInt("version")==1 && phase in labels && at in (now-599)..now)
            ReadyActivity(phase,at)
        }.getOrNull()
    }
}

internal class ReadyFile(
    val id: String,val kind: FileKind,val name: String,val bytes: Int,val modified: Long,
    val preview: ByteArray?,val parts: List<AlbumRef>,
) {
    val extension = name.substringAfterLast('.',"").lowercase(Locale.ROOT)
    val image get() = extension in setOf("jpg","jpeg","heic","png","webp")
    val suffix get() = if (extension=="jpeg") "jpg" else extension
    val mime get() = when (extension) {
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "jpeg","jpg" -> "image/jpeg"
        else -> "image/"+extension
    }
    init {
        require(MediaEntry.key.matches(id) && name.toByteArray().size in 1..768 && !name.startsWith('.') &&
            name.none { it.isISOControl() || it=='/' || it=='\\' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
        require(extension in formats && bytes in 1..8_000_000 && (preview?.size ?: 0)<=21_000)
        require(parts.size in 1..80 && parts.sumOf { it.length - 28 }==bytes)
    }

    companion object {
        fun from(o: JSONObject): ReadyFile {
            val refs = o.getJSONArray("parts").strings(80).map { requireNotNull(AlbumRef.parse(it)) }
            val small = o.optString("preview").takeIf { it.isNotBlank() }?.let {
                require(it.length<=28_000)
                Base64.getDecoder().decode(it)
            }
            return ReadyFile(o.getString("id"),FileKind.read(o.getString("kind")),o.getString("name"),
                o.getInt("bytes"),o.getLong("modified"),small,refs)
        }
    }
}

internal data class ReadyNeed(val kind: FileKind,val formats: List<String>,val maxBytes: Int) {
    init {
        require(maxBytes in 0..500_000_000 && formats.all { it in dev.dheeraj.pocket.sync.formats })
    }
    fun fits(file: ReadyFile) = kind==file.kind && (maxBytes==0 || file.bytes <= maxBytes) &&
        (formats.isEmpty() || file.suffix in formats)
    fun canResize(file: ReadyFile) = kind==file.kind && file.image && !fits(file) &&
        (formats.isEmpty() || "jpg" in formats) && (maxBytes==0 || maxBytes>=1000)
    fun match(files: List<ReadyFile>): ReadyFile? {
        val ordered = files.filter { it.kind==kind }.sortedByDescending { it.modified }
        return ordered.firstOrNull(::fits) ?: ordered.firstOrNull(::canResize) ?: ordered.firstOrNull()
    }
}

internal data class ReadyCard(
    val id: String,val title: String,val sender: String,val sources: List<String>,val quote: String,
    val deadline: String,val form: String,val status: String,val needs: List<ReadyNeed>,val found: Long,
    val layout: String="quote",val primary: String="",val focus: Boolean=false,val dueDate: String="",
) {
    init {
        require(cardID.matches(id) && title.length in 1..128 && quote.length<=440 && deadline.length<=112 && sender.length<=120)
        require(sources.isNotEmpty() && sources.all { it in dev.dheeraj.pocket.sync.sources })
        require(form.isEmpty() || address.matches(form))
        require(status in setOf("none","checked","unavailable","signIn") && needs.map { it.kind }.distinct().size==needs.size)
    }
    val attribution get() = listOfNotNull(sender.takeIf { it.isNotBlank() && it !in sources },
        sources.joinToString(" + ")).joinToString(" · ")

    companion object {
        fun from(o: JSONObject): ReadyCard {
            val needs = o.getJSONArray("needs")
            val card=ReadyCard(o.getString("id"),o.getString("title"),o.getString("sender"),o.getJSONArray("sources").strings(2),
                o.getString("quote"),o.getString("deadline"),o.getString("form"),o.getString("status"),
                List(needs.length().also { require(it<=9) }) { i ->
                    val row = needs.getJSONObject(i)
                    ReadyNeed(FileKind.read(row.getString("kind")),row.getJSONArray("formats").strings(5),row.getInt("maxBytes"))
                },o.getLong("found"))
            val choices=card.needs.map { it.kind.wire } + if (card.form.isNotEmpty()) listOf("form") else emptyList()
            val variant=o.optString("layout")
            val layout=when {
                variant=="form" && card.form.isNotEmpty() -> "form"
                variant=="files" && card.needs.isNotEmpty() -> "files"
                variant=="compact" -> "compact"
                else -> "quote"
            }
            val due=o.optString("dueDate").takeIf { card.deadline.isNotBlank() && it.length==10 &&
                runCatching { java.time.LocalDate.parse(it).toString()==it }.getOrDefault(false) }.orEmpty()
            return card.copy(layout=layout,primary=o.optString("primary").takeIf { it in choices }.orEmpty(),
                focus=o.opt("focus")==true,dueDate=due)
        }
    }
}

internal class ReadyBundle(val key: String,val files: List<ReadyFile>,val dismissed: Set<String>,val enabled: Boolean=true) {
    companion object {
        fun open(data: ByteArray,link: RelayLink): ReadyBundle {
            require(data.size in 29..1_048_576)
            val o = JSONObject(String(RelayPacket.open(data,link.content,link.slot+"/ready/files"),Charsets.UTF_8))
            require(o.getInt("version")==1)
            val key = o.getString("key")
            require(MediaEntry.key.matches(key) && token(Base64.getUrlDecoder().decode(key))==key)
            val array = o.getJSONArray("files")
            val files = List(array.length().also { require(it<=24) }) { ReadyFile.from(array.getJSONObject(it)) }
            require(files.map { it.id }.distinct().size==files.size)
            return ReadyBundle(key,files,o.getJSONArray("dismissed").strings(160).filter(cardID::matches).toSet(),
                o.optBoolean("enabled",true))
        }
    }
}

internal data class ReadyView(
    val files: List<ReadyFile> = emptyList(),val items: List<ReadyCard> = emptyList(),
    val sources: List<String> = emptyList(),val updated: Long=0,val checked: Long=0,val stale: Boolean=false,
    val paired: Boolean=false,val available: Boolean=false,val hidden: Int=0,val note: String?=null,
    val collections: List<PhotoCollection> = emptyList(),val activity: ReadyActivity?=null,val enabled: Boolean=true,
    val nextCheck: Long=0,
) {
    // The VM owns the cadence. A foreground client only reads the encrypted
    // result, allowing the worker time to finish before the first observation.
    fun observeAt(now: Long): Long {
        val due = nextCheck.takeIf { it > 0 } ?: checked.takeIf { it > 0 }?.plus(18_000)
            ?: return now + 900
        return when {
            due > now + 18_480 -> now + 900
            due + 90 > now -> due + 90
            now - due < 300 -> now + 60
            else -> now + 900
        }
    }

    fun ordered(adaptive: Boolean): List<ReadyCard> {
        if (!adaptive) return items.sortedWith(compareByDescending<ReadyCard> { it.found }.thenBy { it.title }.thenBy { it.id })
        val first=items.firstOrNull { it.focus } ?: return items
        return listOf(first)+items.filterNot { it.id==first.id }
    }

    companion object {
        fun read(index: ReadyBundle,data: ByteArray?,hidden: Set<String>): ReadyView {
            val start = ReadyView(files=index.files,paired=true,available=true,hidden=hidden.size,enabled=index.enabled)
            if (data==null || !index.enabled) return start
            require(data.size in 29..196608)
            val body=JSONObject(String(RelayPacket.open(data,index.key,"ready/1/view"),Charsets.UTF_8))
            require(body.getInt("version")==1)
            val items=body.getJSONArray("items")
            val all=List(items.length().also { require(it<=28) }) { ReadyCard.from(items.getJSONObject(it)) }
            require(all.map { it.id }.distinct().size==all.size)
            val suggestions=body.optJSONArray("collections")
            val collections=if (suggestions==null) emptyList() else (0 until minOf(suggestions.length(),6)).mapNotNull {
                runCatching { PhotoCollection.from(suggestions.getJSONObject(it)) }.getOrNull()
            }.distinctBy { it.id }
            val checked=body.getLong("checked")
            val scheduled=body.optLong("nextCheck",0L).takeIf {
                it in 1L..32_503_680_000L && checked in 0L until it && it-checked<=18_480
            } ?: 0L
            return start.copy(items=all.filter { it.id !in index.dismissed && it.id !in hidden },collections=collections,
                sources=body.getJSONArray("connected").strings(2).filter { it in dev.dheeraj.pocket.sync.sources },
                updated=body.getLong("updated"),checked=checked,nextCheck=scheduled,stale=body.getBoolean("stale"))
        }
    }
}
