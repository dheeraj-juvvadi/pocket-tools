package dev.dheeraj.pocket.download.engine

import java.io.IOException
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

/** Reads finished, unprotected DASH manifests with a single period. */
internal object Dash {
    class Track(
        val id: String, val isVideo: Boolean, val codec: Codec?, val bandwidth: Long?,
        val width: Int?, val height: Int?, val fps: Double?, val pieces: List<Piece>,
    )

    class Manifest(val tracks: List<Track>, val seconds: Double?)

    fun parse(text: String, url: String): Manifest {
        // Real manifests never declare a DTD, and refusing one rules out entity expansion.
        if ("<!DOCTYPE" in text) throw EngineException(EngineError.UNSUPPORTED)
        val root = try {
            DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .apply { setErrorHandler(null) }
                .parse(InputSource(StringReader(text.trimStart('\uFEFF', ' ', '\n', '\r', '\t'))))
                .documentElement
        } catch (e: SAXException) {
            throw EngineException(EngineError.UNSUPPORTED, "Unreadable manifest", e)
        } catch (e: IOException) {
            throw EngineException(EngineError.UNSUPPORTED, "Unreadable manifest", e)
        }
        if (root.attribute("type") == "dynamic") throw EngineException(EngineError.LIVE)
        val periods = root.children("Period")
        if (periods.isEmpty()) throw EngineException(EngineError.NO_MEDIA)
        val period = periods.singleOrNull() ?: throw EngineException(EngineError.UNSUPPORTED, "Several periods")
        val seconds = Html.isoSeconds(period.attribute("duration") ?: root.attribute("mediaPresentationDuration"))

        var protected = false
        val tracks = mutableListOf<Track>()
        period.children("AdaptationSet").forEachIndexed { position, set ->
            for (item in set.children("Representation")) {
                fun inherited(name: String) = item.attribute(name) ?: set.attribute(name)
                val codec = Codec.of(inherited("codecs")?.substringBefore(','))
                val type = set.attribute("contentType") ?: inherited("mimeType")?.substringBefore('/')
                val isVideo = type == "video" || codec?.isVideo == true
                if (!isVideo && type != "audio" && codec == null) continue
                if (set.children("ContentProtection").isNotEmpty() || item.children("ContentProtection").isNotEmpty()) {
                    protected = true
                    continue
                }
                val id = item.attribute("id").orEmpty()
                val bandwidth = item.attribute("bandwidth")?.toLongOrNull()
                val base = listOf(root, period, set, item).fold(url) { parent, element ->
                    element.children("BaseURL").firstOrNull()?.let { Links.resolve(parent, it.textContent) } ?: parent
                }
                tracks += Track(
                    id = "$position/$id",
                    isVideo = isVideo,
                    codec = codec,
                    bandwidth = bandwidth,
                    width = inherited("width")?.toIntOrNull(),
                    height = inherited("height")?.toIntOrNull(),
                    fps = inherited("frameRate")?.let(::rate),
                    pieces = pieces(listOf(period, set, item), base, id, bandwidth, seconds),
                )
            }
        }
        if (tracks.isEmpty()) throw EngineException(if (protected) EngineError.PROTECTED else EngineError.NO_MEDIA)
        return Manifest(tracks, seconds)
    }

    private fun pieces(levels: List<Element>, base: String, id: String, bandwidth: Long?, seconds: Double?): List<Piece> {
        val templates = levels.mapNotNull { it.children("SegmentTemplate").firstOrNull() }
        if (templates.isNotEmpty()) return fromTemplate(templates, base, id, bandwidth, seconds)
        val lists = levels.mapNotNull { it.children("SegmentList").firstOrNull() }
        if (lists.isNotEmpty()) return fromList(lists, base)
        return listOf(Piece(base, seconds = seconds ?: 0.0))
    }

    private fun fromTemplate(
        templates: List<Element>, base: String, id: String, bandwidth: Long?, seconds: Double?,
    ): List<Piece> {
        fun attribute(name: String) = templates.asReversed().firstNotNullOfOrNull { it.attribute(name) }
        val scale = attribute("timescale")?.toLongOrNull()?.takeIf { it > 0 } ?: 1
        val firstNumber = attribute("startNumber")?.toLongOrNull() ?: 1
        val media = attribute("media") ?: throw EngineException(EngineError.UNSUPPORTED, "No media template")
        val timeline = templates.asReversed().firstNotNullOfOrNull { it.children("SegmentTimeline").firstOrNull() }

        val segments = mutableListOf<Pair<Long, Long>>()
        fun add(time: Long, duration: Long) {
            if (segments.size >= MAX_SEGMENTS) throw EngineException(EngineError.UNSUPPORTED, "Too many segments")
            segments += time to duration
        }
        if (timeline != null) {
            var time = 0L
            val runs = timeline.children("S")
            runs.forEachIndexed { index, run ->
                time = run.attribute("t")?.toLongOrNull() ?: time
                val duration = run.attribute("d")?.toLongOrNull()?.takeIf { it > 0 } ?: throw EngineException(EngineError.UNSUPPORTED)
                val repeat = run.attribute("r")?.toLongOrNull() ?: 0
                // A negative repeat runs until the next entry, or to the end of the period.
                val end = if (repeat >= 0) time + duration * (repeat + 1) else runs.getOrNull(index + 1)?.attribute("t")?.toLongOrNull()
                    ?: ((seconds ?: throw EngineException(EngineError.UNSUPPORTED)) * scale).toLong()
                while (time < end) {
                    add(time, duration)
                    time += duration
                }
            }
        } else {
            val duration = attribute("duration")?.toLongOrNull()?.takeIf { it > 0 }
            if (duration == null || seconds == null) throw EngineException(EngineError.UNSUPPORTED, "No segment duration")
            val count = ceil(seconds * scale / duration - 0.001).toLong()
            for (index in 0 until count) add(index * duration, duration)
        }

        fun fill(template: String, number: Long, time: Long) = placeholder.replace(template) { match ->
            val value = when (match.groupValues[1]) {
                "RepresentationID" -> return@replace id
                "Number" -> number
                "Bandwidth" -> bandwidth ?: 0
                "Time" -> time
                else -> return@replace "$"
            }
            value.toString().padStart(match.groupValues[2].toIntOrNull() ?: 0, '0')
        }

        fun link(path: String) = Links.resolve(base, path) ?: throw EngineException(EngineError.UNSUPPORTED)
        val header = attribute("initialization")?.let { Piece(link(fill(it, 0, 0))) }
        return listOfNotNull(header) + segments.mapIndexed { index, (time, duration) ->
            Piece(link(fill(media, firstNumber + index, time)), seconds = duration.toDouble() / scale)
        }
    }

    private fun fromList(lists: List<Element>, base: String): List<Piece> {
        val scale = lists.asReversed().firstNotNullOfOrNull { it.attribute("timescale")?.toDoubleOrNull() } ?: 1.0
        val duration = lists.asReversed().firstNotNullOfOrNull { it.attribute("duration")?.toDoubleOrNull() } ?: 0.0
        fun piece(link: String?, range: String?, seconds: Double): Piece {
            val bounds = range?.split('-')?.mapNotNull { it.toLongOrNull() }?.takeIf { it.size == 2 }
            val source = if (link == null) base else Links.resolve(base, link) ?: throw EngineException(EngineError.UNSUPPORTED)
            return Piece(source, bounds?.get(0), bounds?.let { it[1] - it[0] + 1 }, seconds)
        }
        val header = lists.asReversed().firstNotNullOfOrNull { it.children("Initialization").firstOrNull() }
            ?.let { piece(it.attribute("sourceURL"), it.attribute("range"), 0.0) }
        return listOfNotNull(header) + lists.last().children("SegmentURL").map {
            piece(it.attribute("media"), it.attribute("mediaRange"), duration / scale)
        }
    }

    private fun rate(text: String): Double? {
        val parts = text.split('/').mapNotNull { it.toDoubleOrNull() }
        return if (parts.size == 2 && parts[1] > 0) parts[0] / parts[1] else parts.firstOrNull()
    }

    private fun Element.attribute(name: String): String? = getAttribute(name).takeIf { it.isNotEmpty() }

    private fun Element.children(name: String): List<Element> = buildList {
        for (i in 0 until childNodes.length) {
            val node = childNodes.item(i)
            if (node is Element && node.nodeName.substringAfter(':') == name) add(node)
        }
    }

    private const val MAX_SEGMENTS = 50_000
    private val placeholder = Regex("""\$(RepresentationID|Number|Bandwidth|Time|)(?:%0(\d+)d)?\$""")
}
