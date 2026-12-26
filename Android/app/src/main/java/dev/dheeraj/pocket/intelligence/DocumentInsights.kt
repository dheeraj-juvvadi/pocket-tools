package dev.dheeraj.pocket.intelligence

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class Highlights(
    val lines: List<String>,
    val fileStem: String,
    val rankedByNano: Boolean
) {
    val text: String get() = lines.joinToString("\n\n")
}

/**
 * The model may only rank existing lines. Neither generated text nor markup can become
 * a file name, link, command or data in the exported copy.
 */
internal object DocumentInsights {
    private const val maxCharacters = 48_000
    private const val maxLines = 512
    private const val maxLineLength = 230
    private const val maxCandidates = 20
    private const val maxHighlights = 3
    private const val fallbackName = "Recognised text"
    private val controls = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]")
    private val spaces = Regex("[\\s\\p{Z}]+")
    private val unsafeFileText = Regex("[^\\p{L}\\p{M}\\p{N} -]")
    private val sensitive = Regex(
        "(?i)\\b(?:otp|password|passcode|pin|verification code|account number|card number)\\b" +
            "|@|://|www\\.|(?:\\p{Nd}[- ]?){7}"
    )
    private val reserved = Regex("(?i)^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])$")
    private val heading = Regex("(?i)\\b(?:invoice|receipt|statement|report|agenda|minutes|itinerary|booking|ticket|order|certificate)\\b")
    private val important = Regex(
        "(?i)\\b(?:total(?: due)?|amount due|balance due|due date|deadline|depart(?:ure|s)?|arriv(?:al|es)|" +
            "check[- ]?(?:in|out)|meeting|scheduled|decision|agreed|action items?|next steps?|please|" +
            "payment|appointment|must|deliver(?:y)?|submit|confirmed|approved|cancelled|postponed)\\b"
    )
    private val dated = Regex(
        "(?i)\\b(?:\\d{1,4}[-/.]\\d{1,2}[-/.]\\d{1,4}|\\d{1,2}:\\d{2}|" +
            "\\d{1,2}\\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*|" +
            "(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\s+\\d{1,2})\\b"
    )
    private val price = Regex("(?i)(?:[₹$€£¥]|(?:INR|USD|EUR|GBP|Rs\\.?)\\s*)\\s*\\d")
    private val boilerplate = Regex("(?i)^(?:thank you|terms and conditions|page \\d+|www\\.|https?://|all rights reserved)")
    private val indexList = Regex("[1-9][0-9]?(?:\\s*,\\s*[1-9][0-9]?){1,3}")

    /** Cheap suggestion for direct exports. Does not initialise the optional model. */
    fun suggestName(text: String): String {
        val candidates = text.take(1024).lineSequence().map(::cleanLine).filter { it.isNotEmpty() }
            .take(8).mapNotNull { nameFor(it)?.let { name -> name to heading.containsMatchIn(it) } }.toList()
        return (candidates.firstOrNull { it.second } ?: candidates.firstOrNull())?.first ?: fallbackName
    }

    suspend fun summarise(
        text: String,
        rank: suspend (List<String>) -> String? = ::rankOnDevice
    ): Highlights = withContext(Dispatchers.Default) {
        val rows = passages(text)
        val fileName = suggestName(text)
        if (rows.size <= maxHighlights) return@withContext Highlights(rows, fileName, false)
        val scores = IntArray(rows.size) { priority(rows[it], it) }
        val ordered = rows.indices.sortedByDescending { scores[it] }
        val fallback = Highlights(
            ordered.take(maxHighlights).sorted().map(rows::get), fileName, false
        )
        val candidates = (rows.indices.take(3) + ordered).distinct().take(maxCandidates).sorted().map(rows::get)
        val result = try {
            withTimeoutOrNull(6_000L) { rank(candidates) }
        } catch (_: CancellationException) {
            // A cancelled service request can fall back. A cancelled reader must stay closed.
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            // A missing AI service must not take down an otherwise usable OCR tool.
            null
        }
        if (result == null) return@withContext fallback
        fromIndexes(result, candidates, fileName) ?: fallback
    }

    private fun fromIndexes(raw: String, candidates: List<String>, fallbackName: String): Highlights? {
        if (raw.length > 48) return null
        val clean = raw.trim()
        if (!indexList.matches(clean)) return null
        val indices = clean.split(',').map { it.trim().toInt() - 1 }
        if (indices.any { it !in candidates.indices }) return null
        val selected = indices.drop(1)
        if (selected.distinct().size != selected.size) return null
        val title = nameFor(candidates[indices.first()]) ?: fallbackName
        return Highlights(selected.sorted().map(candidates::get), title, true)
    }

    private fun nameFor(line: String): String? {
        val plain = Normalizer.normalize(line, Normalizer.Form.NFKC)
        if (sensitive.containsMatchIn(plain) || boilerplate.containsMatchIn(plain)) return null
        val words = spaces.replace(unsafeFileText.replace(plain, " "), " ").trim(' ', '-')
        val name = words.split(' ').take(7).joinToString(" ").take(48)
            .dropLastWhile(Char::isHighSurrogate).trim(' ', '-')
        return name.takeIf { it.count(Char::isLetter) >= 2 && !reserved.matches(it) }
    }

    private fun cleanLine(text: String): String = spaces.replace(controls.replace(text, " "), " ").trim()

    private fun passages(text: String): List<String> {
        val sentences = BreakIterator.getSentenceInstance(Locale.ROOT)
        val lines = linkedMapOf<String, String>()
        for (line in text.take(maxCharacters).lineSequence()) {
            val normal = cleanLine(line)
            if (normal.isEmpty()) continue
            sentences.setText(normal)
            var start = sentences.first()
            var end = sentences.next()
            while (end != BreakIterator.DONE) {
                while (start < end) {
                    val maxEnd = minOf(end, start + maxLineLength)
                    var stop = maxEnd
                    if (stop < end) {
                        val gap = normal.lastIndexOf(' ', maxEnd)
                        if (gap > start + maxLineLength / 2) stop = gap
                        if (normal[stop - 1].isHighSurrogate()) stop--
                    }
                    val segment = normal.substring(start, stop).trim()
                    if (segment.any(Char::isLetterOrDigit)) {
                        lines.putIfAbsent(segment.lowercase(Locale.ROOT), segment)
                        if (lines.size >= maxLines) return lines.values.toList()
                    }
                    start = stop
                }
                start = end
                end = sentences.next()
            }
        }
        return lines.values.toList()
    }

    private fun priority(line: String, index: Int): Int {
        var score = when (index) { 0 -> 5; 1, 2 -> 2; else -> 0 }
        if (heading.containsMatchIn(line)) score += 4
        if (important.containsMatchIn(line)) score += 7
        if (dated.containsMatchIn(line)) score += 5
        if (price.containsMatchIn(line)) score += 4
        if (line.length in 24..165) score += 2
        if (line.length < 8) score -= 2
        if (boilerplate.containsMatchIn(line)) score -= 10
        return score
    }
}
