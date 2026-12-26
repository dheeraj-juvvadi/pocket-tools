package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object MediaTypes {
    private class Type(val extension: String, val mime: String, val kind: Kind)

    private val types = listOf(
        Type("mp4", "video/mp4", Kind.VIDEO), Type("m4v", "video/x-m4v", Kind.VIDEO),
        Type("webm", "video/webm", Kind.VIDEO), Type("mkv", "video/x-matroska", Kind.VIDEO),
        Type("mov", "video/quicktime", Kind.VIDEO), Type("3gp", "video/3gpp", Kind.VIDEO),
        Type("ts", "video/mp2t", Kind.VIDEO), Type("avi", "video/x-msvideo", Kind.VIDEO),
        Type("flv", "video/x-flv", Kind.VIDEO), Type("mpg", "video/mpeg", Kind.VIDEO),
        Type("mpeg", "video/mpeg", Kind.VIDEO), Type("ogv", "video/ogg", Kind.VIDEO),
        Type("wmv", "video/x-ms-wmv", Kind.VIDEO),
        Type("m4a", "audio/mp4", Kind.AUDIO), Type("mp3", "audio/mpeg", Kind.AUDIO),
        Type("aac", "audio/aac", Kind.AUDIO), Type("ogg", "audio/ogg", Kind.AUDIO),
        Type("oga", "audio/ogg", Kind.AUDIO), Type("opus", "audio/ogg", Kind.AUDIO),
        Type("flac", "audio/flac", Kind.AUDIO), Type("wav", "audio/x-wav", Kind.AUDIO),
        Type("weba", "audio/webm", Kind.AUDIO),
    )
    private val byExtension = types.associateBy { it.extension }
    private val aliases = mapOf(
        "audio/x-m4a" to "m4a", "audio/m4a" to "m4a", "audio/mp3" to "mp3", "audio/opus" to "opus",
        "audio/wav" to "wav", "audio/wave" to "wav", "audio/aacp" to "aac", "video/mp2ts" to "ts",
        "application/mp4" to "mp4", "application/ogg" to "ogg",
    )
    private val hlsMimes = setOf(
        "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl",
    )

    /** For matching media links inside scripts. Leaves out short extensions that are also common words. */
    val linkPattern = "m3u8|mpd|mp4|m4v|webm|mkv|mov|ogv|m4a|mp3|aac|flac|wav|opus|ogg"

    fun kindOf(extension: String?): Kind? = byExtension[extension]?.kind

    fun mimeOf(extension: String): String = byExtension[extension]?.mime ?: "application/octet-stream"

    fun extensionOf(mime: String?): String? =
        aliases[mime] ?: types.firstOrNull { it.mime == mime }?.extension

    fun isHls(mime: String?, url: String): Boolean = mime in hlsMimes || Links.extension(url) == "m3u8"

    fun isDash(mime: String?, url: String): Boolean = mime == "application/dash+xml" || Links.extension(url) == "mpd"

    /** True when a tag's type or link says this is playable media or a stream manifest. */
    fun looksPlayable(mime: String?, url: String): Boolean =
        isHls(mime, url) || isDash(mime, url) || extensionOf(mime) != null || kindOf(Links.extension(url)) != null

    /** Real container from the first bytes. Servers often send the wrong type, so this wins over headers. */
    fun sniff(head: ByteArray): String? {
        fun ascii(at: Int, text: String) =
            head.size >= at + text.length && text.indices.all { head[at + it] == text[it].code.toByte() }

        fun byte(at: Int) = if (at < head.size) head[at].toInt() and 0xFF else -1
        fun contains(text: String) = String(head, 0, min(head.size, 512), Charsets.ISO_8859_1).contains(text)

        return when {
            ascii(4, "ftyp") -> when {
                ascii(8, "M4A") || ascii(8, "M4B") -> "m4a"
                ascii(8, "qt") -> "mov"
                ascii(8, "3g") -> "3gp"
                else -> "mp4"
            }
            ascii(4, "styp") || ascii(4, "moov") || ascii(4, "moof") -> "mp4"
            byte(0) == 0x1A && byte(1) == 0x45 && byte(2) == 0xDF && byte(3) == 0xA3 -> if (contains("webm")) "webm" else "mkv"
            ascii(0, "OggS") -> if (contains("theora")) "ogv" else if (contains("OpusHead")) "opus" else "ogg"
            ascii(0, "ID3") -> "mp3"
            ascii(0, "fLaC") -> "flac"
            ascii(0, "RIFF") && ascii(8, "WAVE") -> "wav"
            ascii(0, "RIFF") && ascii(8, "AVI") -> "avi"
            ascii(0, "FLV") -> "flv"
            byte(0) == 0x47 && (head.size <= 188 || byte(188) == 0x47) && head.size >= 188 -> "ts"
            byte(0) == 0 && byte(1) == 0 && byte(2) == 1 && byte(3) == 0xBA -> "mpg"
            byte(0) == 0xFF && (byte(1) and 0xF6) == 0xF0 -> "aac"
            byte(0) == 0xFF && (byte(1) and 0xE6) == 0xE2 -> "mp3"
            else -> null
        }
    }
}

internal enum class Codec(val label: String) {
    H264("H.264"), HEVC("H.265"), AV1("AV1"), VP9("VP9"), VP8("VP8"),
    AAC("AAC"), MP3("MP3"), OPUS("Opus"), VORBIS("Vorbis"), AC3("Dolby Digital"), FLAC("FLAC");

    val isVideo: Boolean get() = ordinal <= VP8.ordinal

    companion object {
        /** Accepts RFC 6381 tags ("avc1.640028"), yt-dlp names ("h264") and Android MIME types ("video/avc"). */
        fun of(tag: String?): Codec? {
            val name = tag?.trim()?.lowercase()?.removePrefix("video/")?.removePrefix("audio/") ?: return null
            return when {
                name.startsWith("avc") || name.startsWith("h264") -> H264
                name.startsWith("hvc1") || name.startsWith("hev1") || name.startsWith("hevc") || name.startsWith("h265") -> HEVC
                name.startsWith("av01") || name.startsWith("av1") -> AV1
                name.startsWith("vp09") || name.startsWith("vp9") || name == "x-vnd.on2.vp9" -> VP9
                name.startsWith("vp08") || name.startsWith("vp8") || name == "x-vnd.on2.vp8" -> VP8
                name == "mp4a.6b" || name == "mp4a.69" || name == "mp3" || name == "mpeg" -> MP3
                name.startsWith("mp4a") || name.startsWith("aac") -> AAC
                name.startsWith("opus") -> OPUS
                name.startsWith("vorbis") -> VORBIS
                name.startsWith("ac-3") || name.startsWith("ec-3") || name.startsWith("ac3") || name.startsWith("eac3") -> AC3
                name.startsWith("flac") -> FLAC
                else -> null
            }
        }
    }
}

internal enum class Container(val extension: String) { MP4("mp4"), WEBM("webm") }

/**
 * What the platform MediaMuxer can write, taken from AOSP's MPEG4Writer and WebmWriter:
 * AV1 in MP4 arrived in API 34 and Opus in WebM in API 29. MP4 never takes VP9 or Opus.
 */
internal class MuxSupport(private val api: Int) {
    /** Unknown codecs are treated as the common pair for the container, so a missing tag never hides a choice. */
    fun container(video: Codec?, audio: Codec?): Container? {
        val mp4 = (video == null || video == Codec.H264 || video == Codec.HEVC || video == Codec.AV1 && api >= 34) &&
            (audio == null || audio == Codec.AAC)
        val webm = (video == null || video == Codec.VP8 || video == Codec.VP9) &&
            (audio == null || audio == Codec.VORBIS || audio == Codec.OPUS && api >= 29)
        return if (mp4) Container.MP4 else if (webm) Container.WEBM else null
    }
}

internal object Resolution {
    private val standard = listOf(144, 240, 360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)

    /** The "p" number people expect: 1080 for 1920x1080, 1920x800 and 1080x1920 alike. */
    fun lines(width: Int?, height: Int?): Int? {
        if (height == null || height <= 0) return null
        val exact = if (width == null || width <= 0) height else max(min(width, height), max(width, height) * 9 / 16)
        return standard.firstOrNull { abs(it - exact) * 100 <= it * 3 } ?: exact
    }

    fun label(lines: Int?, fps: Double?): String? =
        lines?.let { if (fps != null && fps > 31) "${it}p${fps.roundToInt()}" else "${it}p" }

    /** Reads "720p" or "1080p60" out of a file name. A bare number there is more likely an id. */
    fun fromName(name: String?): Int? = name?.let { withUnit.find(it) }?.groupValues?.get(1)?.toInt()?.takeIf { it in 100..4320 }

    /** Reads a player's own label, which can also be just "720" or "HD 1080". */
    fun fromLabel(label: String?): Int? =
        fromName(label) ?: label?.let { bareNumber.find(it.trim()) }?.groupValues?.get(1)?.toInt()?.takeIf { it in 100..4320 }

    private val withUnit = Regex("""(?<!\d)(\d{3,4})[pP](?![a-zA-Z])""")
    private val bareNumber = Regex("""^\D{0,4}(\d{3,4})$""")
}

internal object Qualities {
    private val codecRank = listOf(Codec.H264, Codec.HEVC, Codec.VP9, Codec.AV1, Codec.VP8).map { it.label }

    /**
     * One choice per resolution and frame-rate class, most widely playable first, then sorted by
     * ascending resolution with audio last.
     */
    fun arrange(all: List<Quality>): List<Quality> {
        val (videos, audios) = all.partition { it.kind == Kind.VIDEO }
        val best = videos
            .groupBy { it.height to ((it.fps ?: 0.0) > 31) }
            .values
            .map { group -> group.minWith(compareBy(::fetchRank, ::playRank, { -(it.bytes ?: 0) })) }
            .sortedWith(compareBy({ it.height ?: 0 }, { it.fps ?: 0.0 }))
        // Prefer a dedicated sound track. Otherwise use the smallest source that carries AAC.
        val sound = audios.minWithOrNull(compareBy(
            { (it.plan as? Plan.File)?.extractAudio == true },
            { (it.plan as? Plan.File)?.sourceBytes ?: Long.MAX_VALUE },
        ))
        return if (sound != null) best + sound else best
    }

    /** A single file resumes better and needs no remuxing, so it beats a stream of the same size. */
    private fun fetchRank(quality: Quality) = if (quality.plan is Plan.File) 0 else 1

    private fun playRank(quality: Quality) = codecRank.indexOf(quality.codec).let { if (it < 0) 1 else it }
}
