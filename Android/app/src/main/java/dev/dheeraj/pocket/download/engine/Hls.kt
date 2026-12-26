package dev.dheeraj.pocket.download.engine

/** One whole or ranged request of a segmented stream, in playback order. */
internal data class Piece(
    val url: String,
    val offset: Long? = null,
    val length: Long? = null,
    val seconds: Double = 0.0,
)

/** Reads finished, unencrypted HLS playlists. Anything encrypted or still live is refused. */
internal object Hls {
    class Variant(
        val url: String, val bandwidth: Long?, val width: Int?, val height: Int?, val fps: Double?,
        val video: Codec?, val audio: Codec?, val audioGroup: String?, val audioOnly: Boolean,
    )

    /** [audio] maps a group to its separate playlist. Groups without one carry their sound in the variant. */
    class Master(val variants: List<Variant>, val audio: Map<String, String>)

    class Media(val pieces: List<Piece>, val seconds: Double)

    fun isMaster(text: String): Boolean = "#EXT-X-STREAM-INF" in text

    fun master(text: String, url: String): Master {
        if ("#EXT-X-SESSION-KEY" in text) throw EngineException(EngineError.PROTECTED)
        val variants = mutableListOf<Variant>()
        val renditions = mutableListOf<Map<String, String>>()
        var pending: Map<String, String>? = null
        for (line in lines(text)) {
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pending = attributes(line)
                line.startsWith("#EXT-X-MEDIA:") -> attributes(line).let { if (it["TYPE"] == "AUDIO") renditions += it }
                line.startsWith("#") -> Unit
                else -> {
                    val tags = pending ?: continue
                    pending = null
                    variants += variant(tags, Links.resolve(url, line) ?: continue)
                }
            }
        }
        val audio = renditions.groupBy { it["GROUP-ID"].orEmpty() }.mapNotNull { (group, choices) ->
            val chosen = choices.firstOrNull { it["DEFAULT"] == "YES" } ?: choices.first()
            chosen["URI"]?.let { Links.resolve(url, it) }?.let { group to it }
        }.toMap()
        if (variants.isEmpty()) throw EngineException(EngineError.NO_MEDIA)
        return Master(variants, audio)
    }

    fun media(text: String, url: String): Media {
        val pieces = mutableListOf<Piece>()
        val nextOffset = mutableMapOf<String, Long>()
        var seconds = 0.0
        var range: Pair<Long, Long?>? = null
        var initialization: Piece? = null
        var gap = false
        for (line in lines(text)) {
            when {
                line.startsWith("#EXTINF:") ->
                    seconds = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-KEY:") ->
                    if (attributes(line)["METHOD"] != "NONE") throw EngineException(EngineError.PROTECTED)
                line.startsWith("#EXT-X-BYTERANGE:") -> range = range(line.substringAfter(':'))
                line.startsWith("#EXT-X-MAP:") -> {
                    val tags = attributes(line)
                    val source = tags["URI"]?.let { Links.resolve(url, it) } ?: throw EngineException(EngineError.UNSUPPORTED)
                    val bytes = tags["BYTERANGE"]?.let(::range)
                    val piece = Piece(source, bytes?.let { it.second ?: 0 }, bytes?.first)
                    // A second header means spliced streams, which can't be appended into one file.
                    if (initialization != null && initialization != piece) throw EngineException(EngineError.UNSUPPORTED)
                    if (initialization == null) pieces += piece
                    initialization = piece
                }
                line == "#EXT-X-GAP" -> gap = true
                line.startsWith("#") -> Unit
                else -> {
                    val source = Links.resolve(url, line) ?: throw EngineException(EngineError.UNSUPPORTED)
                    val offset = range?.let { it.second ?: nextOffset[source] ?: 0 }
                    val length = range?.first
                    if (offset != null && length != null) nextOffset[source] = offset + length
                    if (!gap) pieces += Piece(source, offset, length, seconds)
                    seconds = 0.0
                    range = null
                    gap = false
                }
            }
        }
        if (pieces.none { it.seconds > 0 }) throw EngineException(EngineError.NO_MEDIA)
        if ("#EXT-X-ENDLIST" !in text && "#EXT-X-PLAYLIST-TYPE:VOD" !in text) throw EngineException(EngineError.LIVE)
        return Media(pieces, pieces.sumOf { it.seconds })
    }

    private fun variant(tags: Map<String, String>, url: String): Variant {
        val codecs = tags["CODECS"].orEmpty().split(',').mapNotNull { Codec.of(it) }
        val size = tags["RESOLUTION"]?.lowercase()?.split('x')?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.size == 2 }
        val video = codecs.firstOrNull { it.isVideo }
        return Variant(
            url = url,
            bandwidth = (tags["AVERAGE-BANDWIDTH"] ?: tags["BANDWIDTH"])?.toLongOrNull(),
            width = size?.get(0),
            height = size?.get(1),
            fps = tags["FRAME-RATE"]?.toDoubleOrNull(),
            video = video,
            audio = codecs.firstOrNull { !it.isVideo },
            audioGroup = tags["AUDIO"],
            audioOnly = size == null && video == null && codecs.isNotEmpty(),
        )
    }

    private fun lines(text: String) = text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }

    private fun range(text: String): Pair<Long, Long?>? {
        val parts = text.trim().split('@')
        return parts[0].toLongOrNull()?.let { it to parts.getOrNull(1)?.toLongOrNull() }
    }

    private fun attributes(line: String): Map<String, String> =
        attribute.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim().removeSurrounding("\"") }

    private val attribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
}
