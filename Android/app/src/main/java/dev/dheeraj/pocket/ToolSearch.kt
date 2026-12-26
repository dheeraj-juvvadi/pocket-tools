package dev.dheeraj.pocket

import dev.dheeraj.pocket.extras.ExtraTools
import dev.dheeraj.pocket.fit.FitDraft
import dev.dheeraj.pocket.fit.Framing
import dev.dheeraj.pocket.fit.MAX_EDGE
import dev.dheeraj.pocket.fit.MAX_KB
import dev.dheeraj.pocket.fit.MAX_PIXELS
import dev.dheeraj.pocket.fit.MAX_SET_KB
import java.io.Serializable

/** Only parsed values cross the navigation boundary. The free text stays in search. */
data class UploadSetup(
    val kb: Int? = null, val mb: Boolean = false, val together: Boolean = false,
    val width: Int? = null, val height: Int? = null, val crop: Boolean = false,
) : Serializable {
    val large get() = (kb ?: 0) > MAX_KB
    val exact get() = width != null && height != null

    internal fun draft(batch: Boolean = false): FitDraft {
        val max = if (batch) MAX_SET_KB else MAX_KB
        return FitDraft(
            limit = (kb?.takeIf { it in 1..max } ?: 100).toString(),
            exact = exact, width = width?.toString().orEmpty(), height = height?.toString().orEmpty(),
            framing = if (crop) Framing.Crop else Framing.Fit, maxKB = max,
        ).switchUnit(mb)
    }

    val summary: String get() = listOfNotNull(
        kb?.let { "Under " + draft(batch = true).capLabel + if (together) " in total" else "" },
        if (exact) "$width × $height px" else null,
    ).joinToString("\n")
}

internal data class ToolMatch(val tool: PocketTool, val setup: UploadSetup? = null)

/** Small, local intent rules. No model download, file access or network calls on a keystroke. */
internal object ToolSearch {
    private val words = Regex("""[\p{L}\p{N}]+""")
    private val cap = Regex("""(?<![\p{L}\d.,+-])(\d{1,6}(?:[.,]\d{1,3})?|[.,]\d{1,3})\s*(kb|kilobytes?|mb|megabytes?)\b""")
    private val size = Regex("""(?<![\d.\-])(\d{1,4})\s*(?:px\s*)?(?:x|×|by)\s*(\d{1,4})(?:\s*px)?(?![\d.])""")
    private val filler = setOf("a","an","the","to","in","of","it","my","its","and","is","please","from","i","can",
        "that","this","for","me","how","do","some","into","files","file","these","with","on","want","as","get")
    private val aliases = mapOf(
        "pictures" to "photo", "picture" to "photo", "pics" to "photo", "pic" to "photo", "image" to "photo",
        "images" to "photo", "photos" to "photo", "jpeg" to "jpg", "recording" to "video", "recordings" to "video",
        "movie" to "video", "clip" to "video", "videos" to "video", "pdfs" to "pdf", "documents" to "document",
        "colour" to "color", "colours" to "color", "colors" to "color", "screenshots" to "screenshot",
        "smaller" to "compress", "shrink" to "compress", "reduce" to "compress", "decrease" to "compress",
        "song" to "audio", "music" to "audio", "sound" to "audio", "silent" to "mute", "silence" to "mute",
        "combine" to "merge", "join" to "merge", "turn" to "convert", "scanner" to "scan", "cut" to "trim",
        "youtube" to "link", "reels" to "link", "instagram" to "link", "url" to "link", "offline" to "download",
        "website" to "link", "qrcode" to "qr", "erase" to "remove", "delete" to "remove", "private" to "privacy",
        "make" to "create", "generate" to "create", "signature" to "sign", "signed" to "sign", "lock" to "password",
        "organize" to "organise", "editing" to "edit", "redaction" to "redact", "colourpicker" to "palette",
    )

    private fun tokens(value: String): List<String> = words.findAll(value.lowercase())
        .map { aliases[it.value] ?: it.value }.filter { it !in filler }.toList()

    private data class Entry(val tool: PocketTool, val title: List<String>, val all: Set<String>)
    private val entries by lazy {
        ToolCatalog.all.map { tool ->
            Entry(tool, tokens(tool.title), tokens(listOf(tool.title, tool.summary, tool.group, tool.keywords).joinToString(" ")).toSet())
        }
    }

    private fun direct(terms: List<String>, upload: UploadSetup?): String? {
        val bag = terms.toSet()
        fun has(vararg values: String) = values.any { it in bag }
        val photo = terms.indexOfFirst { it in setOf("photo","jpg","png","webp","heic") }
        val pdf = terms.indexOf("pdf")
        if (has("sift", "sync", "mac", "macbook") || has("pair", "transfer") && has("phone", "screenshot", "computer")) return "sift"
        if (has("qr","barcode")) return when {
            has("scan","read","decode","screenshot","open") -> ExtraTools.QR_READ
            has("create","link","wifi","upi") -> ExtraTools.QR_CREATE
            else -> null
        }
        if (pdf >= 0) return when {
            has("sign") -> ExtraTools.PDF_SIGN
            has("password","protect","unlock","encrypt") -> ExtraTools.PDF_PASSWORD
            has("merge") -> ExtraTools.PDF_MERGE
            has("split","separate","extract") && photo < 0 -> ExtraTools.PDF_SPLIT
            has("organise","move","rotate","reorder","remove") -> ExtraTools.PDF_ORGANIZE
            has("scan","camera","paper") -> "scan"
            photo >= 0 -> if (photo < pdf) ExtraTools.IMAGES_TO_PDF else ExtraTools.PDF_TO_IMAGES
            upload?.kb != null || has("compress","size","limit") -> ExtraTools.PDF_COMPRESS
            else -> null
        }
        if (has("link","download") && !has("screenshot","hide")) return when {
            has("audio","podcast","mp3","m4a") -> "audio"
            has("video","link") -> "download"
            else -> null
        }
        if (has("video","audio","mute")) return when {
            has("mute") || (has("remove","without","strip") && has("audio")) -> "video-mute"
            has("frame","still","screenshot") || photo >= 0 -> "video-frame"
            has("audio") && has("video","extract","convert","separate") -> "video-audio"
            has("trim","split","shorten") -> "video-trim"
            else -> null
        }
        return when {
            has("metadata","gps","exif","location") -> ExtraTools.PHOTO_CLEAN
            has("stitch","scrollshot") || has("merge","long","scrolling") && (has("screenshot") || photo >= 0) -> ExtraTools.STITCH
            has("redact","cover","censor","mask","blur","hide") -> ExtraTools.REDACT
            has("hex","palette","color","eyedropper") && !has("edit","change","adjust") -> "palette"
            has("ocr","words") || has("text") && has("extract","scan","copy","read","screenshot","photo") -> "text"
            has("scan") && has("screenshot") -> ExtraTools.QR_READ
            has("scan","document") && !has("text") -> "scan"
            upload?.kb != null -> "fit"
            upload?.exact == true -> ExtraTools.PHOTO_COMPRESS
            has("fit","form","passport","kb","mb","limit") -> "fit"
            has("resize","compress","webp","convert","heic") -> ExtraTools.PHOTO_COMPRESS
            has("filter","filters","look","looks","crop","edit","rotate","adjust","contrast","film","lightroom") -> "photo"
            else -> null
        }
    }

    private fun parse(text: String, terms: List<String>): UploadSetup? {
        val hit = cap.findAll(text).singleOrNull()
        val mb = hit?.groupValues?.get(2)?.startsWith('m') == true
        val amount = hit?.groupValues?.get(1)?.let { n -> FitDraft(n, mb, maxKB = MAX_SET_KB).kb }
        val bounds = size.findAll(text).singleOrNull()
        val w = bounds?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val h = bounds?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val exact = w in 1..MAX_EDGE && h in 1..MAX_EDGE && w.toLong() * h <= MAX_PIXELS
        if (amount == null && !exact) return null
        return UploadSetup(amount, mb, terms.any { it in setOf("total","combined","together","overall") },
            w.takeIf { exact }, h.takeIf { exact }, "crop" in terms)
    }

    fun find(input: String, category: String = "All"): List<ToolMatch> {
        val text = input.lowercase().trim().take(100)
        if (text.isBlank()) {
            return ToolCatalog.all.filter { category == "All" || it.group == category }.map { ToolMatch(it) }
        }
        val terms = tokens(text)
        val upload = parse(text, terms)
        val target = if (category == "Documents" && upload?.kb != null &&
            terms.none { it in setOf("photo","jpg","png","video") }) ExtraTools.PDF_COMPRESS else direct(terms, upload)
        val candidates = entries.filter { category == "All" || it.tool.group == category }
        if (terms.isEmpty()) return candidates.filter { it.tool.matches(text) }.map { ToolMatch(it.tool) }
        return candidates.mapNotNull { entry ->
            val tool = entry.tool
            val exact = tool.title.equals(text, ignoreCase = true)
            val intent = target == tool.id
            val matches = terms.count { term -> entry.all.any { it.startsWith(term) } }
            if (!exact && !intent && matches < terms.size && !tool.matches(text)) return@mapNotNull null
            val setup = if (!intent) null else when (tool.id) {
                "fit", ExtraTools.PHOTO_COMPRESS -> upload
                ExtraTools.PDF_COMPRESS -> upload?.kb?.let { UploadSetup(it,upload.mb) }
                else -> null
            }
            val rank = (if (exact) 1000 else if (intent) 500 else 0) +
                terms.count { term -> entry.title.any { it.startsWith(term) } } * 10 + matches
            rank to ToolMatch(tool, setup)
        }.sortedByDescending { it.first }.map { it.second }
    }
}
