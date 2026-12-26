package dev.dheeraj.pocket.video

/** The kinds of file Android can write encoded samples into. [muxer] is a `MediaMuxer.OutputFormat`. */
internal enum class Wrapper(val muxer: Int, val extension: String, val mime: String) {
    Mp4(0, "mp4", "video/mp4"),
    WebM(1, "webm", "video/webm"),
    M4a(0, "m4a", "audio/mp4"),
}

internal object Tracks {
    const val AAC = "audio/mp4a-latm"
    private const val DOLBY_VISION = "video/dolby-vision"

    /**
     * The picture to work on. Phones that record Dolby Vision often list the same picture twice, and the plain copy is
     * the one every app can play.
     */
    fun video(mimes: List<String>): Int? {
        val all = mimes.indices.filter { mimes[it].startsWith("video/") }
        return all.firstOrNull { mimes[it] != DOLBY_VISION } ?: all.firstOrNull()
    }

    /** The sound to work on. AAC first, because it is the only kind an MP4 or M4A can always hold. */
    fun audio(mimes: List<String>): Int? {
        val all = mimes.indices.filter { mimes[it].startsWith("audio/") }
        return all.firstOrNull { mimes[it] == AAC } ?: all.firstOrNull()
    }

    /** File types to try for a picture, best first. */
    fun wrappers(video: String): List<Wrapper> = when (video) {
        "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9" -> listOf(Wrapper.WebM, Wrapper.Mp4)
        "video/av01" -> listOf(Wrapper.Mp4, Wrapper.WebM)
        else -> listOf(Wrapper.Mp4)
    }

    fun codec(mime: String): String = when (mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "HEVC"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "H.263"
        "video/mpeg2" -> "MPEG-2"
        DOLBY_VISION -> "Dolby Vision"
        AAC -> "AAC"
        "audio/3gpp" -> "AMR"
        "audio/amr-wb" -> "AMR wideband"
        "audio/mpeg" -> "MP3"
        "audio/mpeg-L2" -> "MP2"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/flac" -> "FLAC"
        "audio/alac" -> "ALAC"
        "audio/raw" -> "PCM"
        "audio/ac3" -> "Dolby Digital"
        "audio/eac3", "audio/eac3-joc" -> "Dolby Digital Plus"
        else -> mime.substringAfter('/').removePrefix("x-").uppercase()
    }

    fun channels(count: Int): String = when (count) {
        1 -> "mono"
        2 -> "stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$count channels"
    }

    fun sampleRate(hertz: Int): String =
        if (hertz % 1000 == 0) "${hertz / 1000} kHz" else "${(hertz / 100.0).toInt() / 10.0} kHz"
}
