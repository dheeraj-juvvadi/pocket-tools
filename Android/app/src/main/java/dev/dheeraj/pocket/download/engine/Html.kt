package dev.dheeraj.pocket.download.engine

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal class FoundMedia(
    val title: String?,
    val thumbnail: String?,
    val seconds: Double?,
    val sources: List<MediaSource>,
)

internal class PageScan(val title: String?, val items: List<FoundMedia>, val frames: List<String>)

/** Reads the media a page declares: video and audio tags, media links, social metadata and JSON-LD. */
internal class Html(private val html: String, private val base: String) {
    private class Tag(val name: String, val attributes: Map<String, String>, val closing: Boolean, val end: Int) {
        operator fun get(name: String) = attributes[name]?.takeIf { it.isNotBlank() }
    }

    private class Draft(var title: String? = null, var thumbnail: String? = null, var seconds: Double? = null) {
        val sources = mutableListOf<MediaSource>()
    }

    private val meta = mutableMapOf<String, String>()
    private val players = mutableListOf<Draft>()
    private val links = mutableListOf<Draft>()
    private val declared = mutableListOf<Draft>()
    private val scripts = StringBuilder()
    private val frames = mutableListOf<String>()
    private var pageTitle: String? = null

    fun scan(): PageScan {
        walk()
        val social = Draft(thumbnail = meta["og:image"]?.let(::absolute)).also { draft ->
            for (key in SOCIAL_KEYS) {
                val type = meta["og:video:type"].takeIf { key.startsWith("og:video") }
                draft.add(meta[key], type, needsMediaHint = true, height = meta["og:video:height"]?.toIntOrNull())
            }
        }
        // Metadata describes the page's main media, so with one player it is the same item.
        val main = (players.filter { it.sources.isNotEmpty() }.singleOrNull() ?: declared.singleOrNull())
        if (main != null && social.sources.isNotEmpty()) {
            main.sources += social.sources.filter { new -> main.sources.none { it.url == new.url } }
            main.thumbnail = main.thumbnail ?: social.thumbnail
        } else if (social.sources.isNotEmpty()) {
            declared += social
        }

        var items = merge(players + declared + links)
        if (items.isEmpty()) items = merge(scriptLinks())
        return PageScan(meta["og:title"] ?: pageTitle, items.map(::finish), frames.distinct())
    }

    private fun walk() {
        var player: Draft? = null
        var link: Triple<String, String?, Int>? = null
        var at = 0
        while (true) {
            at = html.indexOf('<', at)
            if (at < 0) return
            if (html.startsWith("<!--", at)) {
                at = html.indexOf("-->", at + 4).let { if (it < 0) return else it + 3 }
                continue
            }
            val tag = tagAt(at)
            if (tag == null) {
                at++
                continue
            }
            val start = at
            at = tag.end
            when (tag.name) {
                "title" -> if (!tag.closing) {
                    val end = closeOf("title", at)
                    if (pageTitle == null) pageTitle = plain(html.substring(at, end))
                    at = end
                }
                "script", "style" -> if (!tag.closing) {
                    val end = closeOf(tag.name, at)
                    if (tag.name == "script") script(tag, html.substring(at, end))
                    at = end
                }
                "meta" -> {
                    val key = tag["property"] ?: tag["name"] ?: tag["itemprop"]
                    val content = tag["content"]
                    if (key != null && content != null) meta.putIfAbsent(key.lowercase(), content)
                }
                "video", "audio" -> if (tag.closing) {
                    player = null
                } else {
                    player = Draft(tag["title"] ?: tag["aria-label"] ?: tag["data-title"], tag["poster"]?.let(::absolute))
                    players += player
                    player.add(tag["src"] ?: tag["data-src"], tag["type"])
                }
                "source" -> player?.add(
                    tag["src"] ?: tag["data-src"], tag["type"],
                    label = tag["label"] ?: tag["title"] ?: tag["size"] ?: tag["res"],
                )
                "a" -> if (tag.closing) {
                    link?.let { (href, name, from) ->
                        val text = plain(html.substring(from, maxOf(from, start)))
                        links += Draft(name ?: text.takeUnless { it.lowercase() in GENERIC }).also { it.add(href, null, true) }
                    }
                    link = null
                } else {
                    val href = tag["href"]?.takeIf { url -> absolute(url)?.let { MediaTypes.looksPlayable(null, it) } == true }
                    link = href?.let { Triple(it, tag["title"], at) }
                }
                "link" -> if (tag["as"] == "video" || tag["itemprop"].equals("contentUrl", ignoreCase = true)) {
                    declared += Draft().also { it.add(tag["href"], tag["type"], true) }
                }
                "iframe" -> if (!tag.closing) (tag["src"] ?: tag["data-src"])?.let(::absolute)?.let { frames += it }
            }
        }
    }

    private fun script(tag: Tag, body: String) {
        if (tag["type"].equals("application/ld+json", ignoreCase = true)) {
            try {
                structured(JSONTokener(body.trim()).nextValue())
            } catch (_: JSONException) {
                // Broken metadata is common and never fatal.
            }
        } else if (scripts.length < SCRIPT_LIMIT) {
            scripts.append(body).append('\n')
        }
    }

    private fun structured(node: Any?) {
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) structured(node.opt(i))
            is JSONObject -> {
                val type = node.opt("@type")?.toString().orEmpty()
                if ("VideoObject" in type || "AudioObject" in type) {
                    val image = node.opt("thumbnailUrl").let { if (it is JSONArray) it.opt(0) else it } as? String
                    val draft = Draft(node.opt("name") as? String, image?.let(::absolute), isoSeconds(node.opt("duration") as? String))
                    draft.add(node.opt("contentUrl") as? String, node.opt("encodingFormat") as? String)
                    if (draft.sources.isNotEmpty()) declared += draft
                    else (node.opt("embedUrl") as? String)?.let(::absolute)?.let { frames += it }
                }
                for (key in node.keys()) structured(node.opt(key).takeIf { it is JSONObject || it is JSONArray })
            }
        }
    }

    /** Last resort for players configured in JavaScript. */
    private fun scriptLinks(): List<Draft> {
        val text = scripts.toString().replace("\\/", "/").replace("\\u0026", "&").replace("\\u002F", "/")
        return scriptPattern.findAll(text).map { match -> Draft().also { it.add(decode(match.value), null, true) } }.toList()
    }

    private fun Draft.add(
        link: String?, type: String?, needsMediaHint: Boolean = false, label: String? = null, height: Int? = null,
    ) {
        val url = link?.let(::absolute) ?: return
        val mime = type?.substringBefore(';')?.trim()?.lowercase()
        if (needsMediaHint && !MediaTypes.looksPlayable(mime, url)) return
        if (mime != null && (mime.startsWith("text/") || mime.startsWith("image/"))) return
        if (sources.any { it.url == url }) return
        val lines = Resolution.fromLabel(label) ?: Resolution.fromName(Links.name(url)) ?: height
        sources += MediaSource(url, Links.refererFor(base, url), label, lines)
    }

    /** Joins drafts that share a link, so the same video in a tag and in metadata is listed once. */
    private fun merge(drafts: List<Draft>): List<Draft> {
        val merged = mutableListOf<Draft>()
        for (draft in drafts) {
            if (draft.sources.isEmpty()) continue
            val same = merged.firstOrNull { it.sources.any { a -> draft.sources.any { b -> a.url == b.url } } }
            if (same == null) {
                merged += draft
                continue
            }
            same.sources += draft.sources.filter { new -> same.sources.none { it.url == new.url } }
            same.title = same.title ?: draft.title
            same.thumbnail = same.thumbnail ?: draft.thumbnail
            same.seconds = same.seconds ?: draft.seconds
        }
        return merged
    }

    private fun finish(draft: Draft) =
        FoundMedia(draft.title?.let(::plain)?.takeIf { it.isNotEmpty() }, draft.thumbnail, draft.seconds, draft.sources.toList())

    private fun absolute(link: String): String? = Links.resolve(base, link)

    private fun closeOf(name: String, from: Int): Int =
        html.indexOf("</$name", from, ignoreCase = true).let { if (it < 0) html.length else it }

    private fun tagAt(start: Int): Tag? {
        var i = start + 1
        val closing = html.getOrNull(i) == '/'
        if (closing) i++
        val nameStart = i
        while (i < html.length && (html[i].isLetterOrDigit() || html[i] == '-')) i++
        if (i == nameStart || !html[nameStart].isLetter()) return null
        val name = html.substring(nameStart, i).lowercase()
        val attributes = mutableMapOf<String, String>()
        while (i < html.length && html[i] != '>') {
            if (html[i].isWhitespace() || html[i] == '/') {
                i++
                continue
            }
            val keyStart = i
            while (i < html.length && !html[i].isWhitespace() && html[i] != '=' && html[i] != '>' && (html[i] != '/' || i == keyStart)) i++
            val key = html.substring(keyStart, i).lowercase()
            while (i < html.length && html[i].isWhitespace()) i++
            var value = ""
            if (html.getOrNull(i) == '=') {
                i++
                while (i < html.length && html[i].isWhitespace()) i++
                val quote = html.getOrNull(i)
                if (quote == '"' || quote == '\'') {
                    val end = html.indexOf(quote, i + 1).let { if (it < 0) html.length else it }
                    value = html.substring(minOf(i + 1, end), end)
                    i = minOf(end + 1, html.length)
                } else {
                    val from = i
                    while (i < html.length && !html[i].isWhitespace() && html[i] != '>') i++
                    value = html.substring(from, i)
                }
            } else if (i == keyStart) {
                i++
            }
            attributes.putIfAbsent(key, decode(value).trim())
        }
        return Tag(name, attributes, closing, minOf(i + 1, html.length))
    }

    companion object {
        private const val SCRIPT_LIMIT = 4 * 1024 * 1024
        private val SOCIAL_KEYS = listOf(
            "og:video:secure_url", "og:video:url", "og:video", "og:audio:secure_url", "og:audio:url", "og:audio",
            "twitter:player:stream", "contenturl",
        )
        private val GENERIC = setOf("", "download", "download video", "watch", "play", "here", "click here", "video", "mp4", "webm", "link")
        private val scriptPattern =
            Regex("""https?://[^\s"'<>\\]+?\.(?:${MediaTypes.linkPattern})(?:\?[^\s"'<>\\]*)?(?=["'\s<>\\]|$)""", RegexOption.IGNORE_CASE)
        private val markup = Regex("<[^>]*>")
        private val spaces = Regex("\\s+")
        private val entity = Regex("&(#[xX]?[0-9a-fA-F]+|[a-zA-Z]+);?")
        private val named = mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
            "ndash" to "\u2013", "mdash" to "\u2014", "hellip" to "\u2026", "rsquo" to "\u2019", "lsquo" to "\u2018",
            "ldquo" to "\u201C", "rdquo" to "\u201D", "middot" to "\u00B7", "bull" to "\u2022",
        )
        private val isoDuration = Regex("""P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?""")

        fun decode(text: String): String = if ('&' !in text) text else entity.replace(text) { match ->
            val code = match.groupValues[1]
            val number = when {
                code.startsWith("#x", ignoreCase = true) -> code.drop(2).toIntOrNull(16)
                code.startsWith("#") -> code.drop(1).toIntOrNull()
                else -> null
            }
            when {
                number != null && Character.isValidCodePoint(number) && number > 0 -> String(Character.toChars(number))
                // "&copy=1" in a link is a parameter, so an entity without its semicolon only counts for &amp.
                !match.value.endsWith(";") && code != "amp" -> match.value
                else -> named[code] ?: match.value
            }
        }

        fun plain(text: String): String = decode(markup.replace(text, " ")).replace(spaces, " ").trim()

        fun isoSeconds(text: String?): Double? {
            val parts = isoDuration.matchEntire(text ?: return null)?.groupValues ?: return null
            fun part(index: Int) = parts[index].toDoubleOrNull() ?: 0.0
            return (part(1) * 86_400 + part(2) * 3_600 + part(3) * 60 + part(4)).takeIf { it > 0 }
        }
    }
}
