package dev.dheeraj.pocket.video

/** The four tools. Titles match the entries in the app's own list. */
internal enum class VideoTool(val id: String, val title: String, val fact: String) {
    Trim("video-trim", "Trim video", "Keep one part of a video. It isn’t re-encoded, so the picture stays as sharp as it was."),
    Mute("video-mute", "Mute video", "Save a copy with the sound taken out. The picture isn’t re-encoded."),
    Audio("video-audio", "Extract audio", "Save a video’s own sound as an M4A file. It isn’t re-encoded."),
    Frame("video-frame", "Save a frame", "Pick any single frame and save it as a JPG at the video’s full size.");

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
    }
}

/** File names for results. */
internal object Names {
    /** Leaves room for what [result] adds, and for the number a file manager adds to a name that is taken. */
    private const val MAX_BYTES = 180
    private const val FORBIDDEN = "\\/:*?\"<>|"
    private val extension = Regex("""\.(?:[A-Za-z][A-Za-z0-9]{1,4}|3g[p2])$""")
    private val spaces = Regex("""\s+""")

    /** The source's name without its extension, safe on every Android file system. */
    fun base(name: String?): String {
        val clean = StringBuilder()
        var bytes = 0
        for (point in name.orEmpty().replace(extension, "").codePoints().toArray()) {
            val piece = if (point.isAllowed()) String(Character.toChars(point)) else " "
            bytes += piece.toByteArray().size
            if (bytes > MAX_BYTES) break
            clean.append(piece)
        }
        return clean.replace(spaces, " ").trim(' ', '.').ifEmpty { "Video" }
    }

    private fun Int.isAllowed(): Boolean = when (Character.getType(this).toByte()) {
        Character.CONTROL, Character.SURROGATE, Character.PRIVATE_USE -> false
        // Joiners shape Indic scripts and emoji. Other invisible characters only disguise a name.
        Character.FORMAT -> this == 0x200C || this == 0x200D
        else -> this > 127 || toChar() !in FORBIDDEN
    }

    fun result(tool: VideoTool, source: String?, extension: String, timeUs: Long = 0): String = base(source) + when (tool) {
        VideoTool.Trim -> " clip"
        VideoTool.Mute -> " muted"
        VideoTool.Audio -> ""
        // Colons aren't allowed in file names.
        VideoTool.Frame -> " at " + Clock.exact(timeUs).replace(':', '.')
    } + "." + extension
}
