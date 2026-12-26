package dev.dheeraj.pocket.download.engine

import java.net.IDN
import java.net.MalformedURLException
import java.net.URL
import java.net.URLDecoder

/** Finds, checks and joins web links. Everything it returns is an ASCII http(s) URL without credentials. */
internal object Links {
    private val schemed = Regex("""https?://[^\s<>"`\\]+""", RegexOption.IGNORE_CASE)
    private val bare = Regex("""(?:[\p{L}\p{N}-]+\.)+\p{L}{2,}(?::\d{1,5})?(?:[/?#]\S*)?""")
    private val asciiHost = Regex("[a-z0-9_](?:[a-z0-9._-]*[a-z0-9])?")
    private val ipv6Host = Regex("\\[[0-9a-fA-F:.]+]")

    private val GENERIC_NAMES = setOf("master", "index", "playlist", "manifest", "stream", "video", "chunklist")
    private const val TRAILING = ".,;:!?'*)]}»”’"
    private const val URL_CHARS = "-._~:/?[]@!$&'()*+,;="

    /** First link in clipboard or share text. A bare domain needs a path or www, so "notes.txt" is not a link. */
    fun find(text: String): String? {
        schemed.find(text)?.let { return normalize(trimTail(it.value)) }
        val token = text.trim()
        val hasShape = '/' in token || token.startsWith("www.", ignoreCase = true)
        return if (hasShape && bare.matches(token)) normalize("https://" + trimTail(token)) else null
    }

    /** Like [find], but also accepts a plain domain, because the user submitted it on purpose. */
    fun require(text: String): String {
        find(text)?.let { return it }
        val token = text.trim()
        if (bare.matches(token)) normalize("https://" + trimTail(token))?.let { return it }
        throw EngineException(EngineError.INVALID_LINK)
    }

    fun normalize(raw: String): String? {
        val url = parse(raw) ?: return null
        val scheme = url.protocol.lowercase()
        if (scheme != "http" && scheme != "https" || url.userInfo != null) return null
        val host = hostOf(url.host) ?: return null
        if (url.port != -1 && url.port !in 1..65535) return null
        val port = if (url.port == -1 || url.port == url.defaultPort) "" else ":${url.port}"
        val file = url.file.let { if (it.startsWith("/")) it else "/$it" }
        val fragment = url.ref?.takeIf { it.isNotEmpty() }?.let { "#" + escape(it) }.orEmpty()
        return "$scheme://$host$port${escape(file)}$fragment"
    }

    /** Joins a link found on a page or in a manifest. Null for blob:, data:, javascript: and broken links. */
    fun resolve(base: String, reference: String): String? {
        val text = reference.trim()
        if (text.isEmpty() || text.startsWith("#")) return null
        val joined = try {
            if (text.startsWith("?")) withoutQuery(base) + text else URL(URL(base), text).toString()
        } catch (_: MalformedURLException) {
            return null
        }
        return normalize(joined)?.substringBefore('#')
    }

    fun withoutQuery(url: String): String = url.substringBefore('#').substringBefore('?')

    fun host(url: String): String = parse(url)?.host.orEmpty().lowercase().removePrefix("www.")

    /** What a browser sends by default: the full page on the same origin, only the origin elsewhere. */
    fun refererFor(page: String, target: String): String? {
        val from = origin(page) ?: return null
        val to = origin(target) ?: return null
        return when {
            from == to -> page.substringBefore('#')
            from.startsWith("https:") && to.startsWith("http:") -> null
            else -> "$from/"
        }
    }

    fun extension(url: String): String? =
        lastSegment(url).substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }

    /** File name in the link without its media extension, or null when there is nothing readable. */
    fun name(url: String): String? {
        val segment = lastSegment(url)
        val decoded = try {
            URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            segment
        }
        val stem = if (MediaTypes.looksPlayable(null, url)) decoded.substringBeforeLast('.') else decoded
        return stem.replace('_', ' ').trim().takeIf { it.isNotEmpty() && it.lowercase() !in GENERIC_NAMES }
    }

    private fun origin(url: String): String? = parse(url)?.let {
        val port = if (it.port == -1 || it.port == it.defaultPort) "" else ":${it.port}"
        "${it.protocol}://${it.host}$port"
    }

    private fun lastSegment(url: String) = withoutQuery(url).substringAfter("://").substringAfter('/', "").substringAfterLast('/')

    private fun parse(raw: String): URL? = try {
        URL(raw)
    } catch (_: MalformedURLException) {
        null
    }

    private fun hostOf(host: String): String? {
        if (ipv6Host.matches(host)) return host
        val ascii = try {
            IDN.toASCII(host.trimEnd('.'), IDN.ALLOW_UNASSIGNED).lowercase()
        } catch (_: IllegalArgumentException) {
            return null
        }
        return ascii.takeIf { asciiHost.matches(it) && ('.' in it || it == "localhost") }
    }

    private fun trimTail(link: String): String {
        var end = link.length
        while (end > 0 && link[end - 1] in TRAILING) {
            val balanced = link[end - 1] == ')' &&
                link.substring(0, end).let { part -> part.count { it == '(' } >= part.count { it == ')' } }
            if (balanced) break
            end--
        }
        return link.substring(0, end)
    }

    private fun escape(text: String): String = buildString(text.length + 8) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '%' && i + 2 < text.length && isHex(text[i + 1]) && isHex(text[i + 2]) -> append(c)
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in URL_CHARS -> append(c)
                else -> {
                    val end = i + Character.charCount(text.codePointAt(i))
                    for (byte in text.substring(i, end).toByteArray()) append("%%%02X".format(byte.toInt() and 0xFF))
                    i = end - 1
                }
            }
            i++
        }
    }

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
