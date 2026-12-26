package dev.dheeraj.pocket.intelligence

import dev.dheeraj.pocket.download.engine.Links
import dev.dheeraj.pocket.download.engine.MediaTypes
import dev.dheeraj.pocket.extras.CodeAction
import dev.dheeraj.pocket.extras.FoundCode
import dev.dheeraj.pocket.extras.QrPayload
import java.net.URI
import java.net.URLDecoder
import java.time.DateTimeException
import java.time.LocalDate

internal enum class ScreenshotVerb(val label: String) {
    Download("Download media"), Open("Open link"), Link("Copy link"), Read("Read text"),
    Code("Copy code"), Qr("Copy QR text"), Wifi("Copy Wi-Fi password"), Upi("Copy UPI ID"),
    Email("Copy email"), Phone("Copy phone"), Address("Copy address"),
    Amount("Copy amount"), Date("Copy date"), Reference("Copy reference")
}

internal data class ScreenshotSuggestion(val verb: ScreenshotVerb, val value: String = "") {
    val detail: String? = when (verb) {
        ScreenshotVerb.Open, ScreenshotVerb.Download -> Links.host(value)
        ScreenshotVerb.Code, ScreenshotVerb.Qr, ScreenshotVerb.Wifi,
        ScreenshotVerb.Read, ScreenshotVerb.Link -> null
        else -> value
    }
}

/** Extract exact values only. A detected code, including a payment request, is never an intent. */
internal object ScreenshotInsights {
    private val unsafe = Regex("""[\p{Cf}\p{Cc}\p{Zl}\p{Zp}]""")
    private val scheme = Regex("""(?i)^[a-z][a-z0-9+.-]*:""")
    private val link = Regex("""(?i)(?:^|[\s(<\[“])((?:https?://|www\.|(?:[a-z0-9-]{1,63}\.){1,20}[a-z]{2,24}/)[^\s<>"]+)""")
    private val email = Regex("""(?i)(?<![\w.+-])[\w%+-]+(?:\.[\w%+-]+){0,20}@(?:[a-z0-9-]{1,63}\.){1,20}[a-z]{2,24}\b""")
    private val phone = Regex("""(?<![\w/-])(?:\+?\d[\d ()-]{6,22}\d)(?![\w/-])""")
    private val phoneLabel = Regex("""(?i)\b(?:call|contact|mobile|tel|phone|whatsapp|cell)\b""")
    private val code = Regex(
        """(?i)\b(?:otp|(?:verification|security|sign[- ]in|promo|discount|coupon) code|one[- ]time (?:password|code))\b(?: is)?[\s:#-]{1,8}([a-z0-9]{4,12})\b"""
    )
    private val codeBefore = Regex("""(?i)\b(\d{4,8})\s+is (?:your |the )?(?:otp|verification code|security code)\b""")
    private const val figure = """\d{1,12}(?:[,.]\d{2,3}){0,5}(?:\.\d)?(?!\d|[.,]\d)"""
    private val amount = Regex(
        """(?i)(?:(?:[₹$€£¥]|\b(?:INR|USD|EUR|GBP|Rs\.?))\s*$figure|(?<![\d,.])$figure\s*(?:INR|USD|EUR|GBP)\b)"""
    )
    private val total = Regex("""(?i)\b(?:total|amount due|balance due|paid|payable)\b""")
    private val numericDate = Regex("""\b(?:(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})|(\d{1,2})[-/.](\d{1,2})[-/.](\d{4}))\b""")
    private val months = "january february march april may june july august september october november december".split(' ')
    private val namedDate = Regex("""(?i)\b(?:(\d{1,2}) ([a-z]{3,9})|([a-z]{3,9}) (\d{1,2})),? (\d{4})\b""")
    private val dateLabel = Regex("""(?i)\b(?:due|deadline|departure|appointment|expires|valid until|scheduled)\b""")
    private val street = Regex("""(?i)\b(?:street|st|avenue|ave|lane|ln|road|rd|boulevard|blvd|drive|nagar|marg|sector|cross|layout)\b""")
    private val addressLabel = Regex("""(?i)^(?:(?:delivery|shipping|billing) )?address\s*[:.-]\s*""")

    fun suggest(text: String, codes: List<FoundCode> = emptyList()): List<ScreenshotSuggestion> {
        val rows = text.take(16_384).lineSequence().map { it.trim() }
            .filter { it.length in 2..2048 && !unsafe.containsMatchIn(it) }.take(180).toList()
        val qr = codes.filter { it.format == "QR code" && it.text.length in 1..2048 }.take(4)
        val links = (qr.mapNotNull { webLink(it.text.trim()) } +
            rows.asSequence().flatMap { link.findAll(it) }.take(12)
                .mapNotNull { webLink(it.groupValues[1], prose = true) }.toList()).distinct()
        val media = links.firstOrNull(::isMedia)
        val target = media ?: links.firstOrNull()
        val fields = qr.flatMap(::cardFields) + rows.filter { it.length <= 256 && !link.containsMatchIn(it) }
        val actions = mutableMapOf<ScreenshotVerb, ScreenshotSuggestion>()
        fun offer(verb: ScreenshotVerb, value: String?) {
            if (!value.isNullOrBlank()) actions.putIfAbsent(verb, ScreenshotSuggestion(verb, value))
        }
        offer(ScreenshotVerb.Download, media)
        offer(ScreenshotVerb.Open, target)
        for (item in qr) {
            val action = qrValue(item) ?: continue
            offer(action.verb, action.value)
        }
        offer(ScreenshotVerb.Code, fields.firstNotNullOfOrNull { line ->
            (code.find(line) ?: codeBefore.find(line))?.groupValues?.get(1)
                ?.takeIf { token -> token.any(Char::isDigit) || token.all(Char::isUpperCase) }
        })
        offer(ScreenshotVerb.Link, target)
        offer(ScreenshotVerb.Amount, preferred(fields, total) { amount.find(it)?.value })
        offer(ScreenshotVerb.Date, preferred(fields, dateLabel, ::date))
        offer(ScreenshotVerb.Email, fields.firstNotNullOfOrNull { email.find(it)?.value })
        offer(ScreenshotVerb.Phone, fields.firstNotNullOfOrNull(::telephone))
        offer(ScreenshotVerb.Address, fields.firstNotNullOfOrNull(::address))
        val read = rows.any { line -> line.count(Char::isLetterOrDigit) >= 5 }
        return actions.values.take(if (read) 4 else 5) +
            if (read) listOf(ScreenshotSuggestion(ScreenshotVerb.Read)) else emptyList()
    }

    private fun cardFields(qr: FoundCode): List<String> {
        if (!qr.text.startsWith("BEGIN:VCARD", true)) return emptyList()
        return qr.text.lineSequence().take(32).mapNotNull { row ->
            val value = row.substringAfter(':', "").trim()
            if (value.length !in 1..160 || unsafe.containsMatchIn(value)) return@mapNotNull null
            when (row.substringBefore(':').substringBefore(';').uppercase()) {
                "TEL" -> "Tel: $value"
                "EMAIL" -> value
                "ADR" -> "Address: " + value.split(';').filter(String::isNotBlank).joinToString(", ")
                else -> null
            }
        }.toList()
    }

    private fun qrValue(qr: FoundCode): ScreenshotSuggestion? {
        val text = qr.text.trim()
        if (text.isBlank() || unsafe.containsMatchIn(text)) return null
        return when (text.substringBefore(':', "").lowercase()) {
            "tel" -> telephone(text)?.let { ScreenshotSuggestion(ScreenshotVerb.Phone, it) }
            "mailto" -> email.find(text)?.let { ScreenshotSuggestion(ScreenshotVerb.Email, it.value) }
            "wifi" -> (qr.action as? CodeAction.Wifi)?.password?.let { ScreenshotSuggestion(ScreenshotVerb.Wifi, it) }
            "upi" -> {
                val id = text.substringAfter('?', "").split('&').firstOrNull { it.startsWith("pa=") } ?: return null
                val payee = try { URLDecoder.decode(id.drop(3), "UTF-8") } catch (_: IllegalArgumentException) { return null }
                payee.takeIf(QrPayload::isUpiAddress)?.let { ScreenshotSuggestion(ScreenshotVerb.Upi, it) }
            }
            else -> if (scheme.containsMatchIn(text) || webLink(text) != null) null
                else ScreenshotSuggestion(ScreenshotVerb.Qr, text)
        }
    }

    /** Never resolve a host or follow a redirect while examining a screenshot. */
    private fun webLink(token: String, prose: Boolean = false): String? {
        if (token.length !in 5..2048 || unsafe.containsMatchIn(token) || token.any(Char::isWhitespace) ||
            '\\' in token || link.matchEntire(token)?.groupValues?.get(1) != token) return null
        val absolute = if (token.startsWith("http://", true) || token.startsWith("https://", true)) token else "https://$token"
        val clean = if (prose) Links.find(absolute) else Links.normalize(absolute)
        if (clean == null) return null
        val uri = runCatching { URI(clean) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        if (uri.userInfo != null || '.' !in host || !host.last().isLetter() ||
            host.substringAfterLast('.') in setOf("local", "localhost", "internal", "lan", "home")) return null
        return clean
    }

    private fun isMedia(url: String): Boolean {
        if (MediaTypes.looksPlayable(null, url)) return true
        val uri = URI(url)
        val path = uri.rawPath.orEmpty().trim('/').lowercase()
        if (path.isEmpty()) return false
        val first = path.substringBefore('/')
        return when (Links.host(url)) {
            "youtu.be", "vm.tiktok.com", "vt.tiktok.com", "fb.watch", "dai.ly" -> true
            "youtube.com", "m.youtube.com", "music.youtube.com" ->
                first == "watch" && uri.rawQuery.orEmpty().split('&').any { it.startsWith("v=") && it.length > 2 } ||
                    '/' in path && first in setOf("shorts", "live", "embed")
            "vimeo.com", "player.vimeo.com" -> path.substringAfterLast('/').all(Char::isDigit)
            "instagram.com" -> '/' in path && first in setOf("p", "reel", "reels", "tv")
            "x.com", "twitter.com" -> "/status/" in path
            "tiktok.com" -> "/video/" in path
            "facebook.com", "m.facebook.com" -> "/videos/" in path || first == "reel" || first == "watch"
            "dailymotion.com" -> first == "video"
            "soundcloud.com" -> '/' in path
            else -> false
        }
    }

    private fun preferred(rows: List<String>, signal: Regex, match: (String) -> String?): String? =
        rows.firstNotNullOfOrNull { if (signal.containsMatchIn(it)) match(it) else null }
            ?: rows.firstNotNullOfOrNull(match)

    private fun telephone(line: String): String? {
        val number = phone.find(line)?.value ?: return null
        val digits = number.count(Char::isDigit)
        if (digits !in 8..15 || numericDate.containsMatchIn(number)) return null
        return number.takeIf {
            it.startsWith('+') || phoneLabel.containsMatchIn(line) ||
                line == it && digits == 10 && it.first() in '6'..'9'
        }
    }

    private fun address(line: String): String? {
        val body = line.replaceFirst(addressLabel, "").trim()
        if (body.length !in 10..150 || body.count(Char::isLetter) < 5 || '@' in body) return null
        val labeled = body != line
        if (!labeled && (!body.trimStart('#').first().isDigit() || !street.containsMatchIn(body))) return null
        return body.takeIf { it.any(Char::isDigit) || street.containsMatchIn(it) }
    }

    private fun date(line: String): String? {
        val match = namedDate.find(line) ?: numericDate.find(line) ?: return null
        val values = match.groupValues
        val day: Int
        val month: Int
        val year: Int
        if (values.size == 6) {
            day = (values[1] + values[4]).toInt()
            val name = (values[2] + values[3]).lowercase()
            month = months.indexOfFirst { it == name || it.take(3) == name || it == "september" && name == "sept" } + 1
            year = values[5].toInt()
        } else {
            year = (values[1] + values[6]).toInt()
            day = (values[3] + values[4]).toInt()
            month = (values[2] + values[5]).toInt()
        }
        if (year !in 1900..2199) return null
        try {
            if (month > 12 && values.size == 7 && values[1].isEmpty()) LocalDate.of(year, day, month)
            else LocalDate.of(year, month, day)
        } catch (_: DateTimeException) {
            return null
        }
        return match.value
    }
}
