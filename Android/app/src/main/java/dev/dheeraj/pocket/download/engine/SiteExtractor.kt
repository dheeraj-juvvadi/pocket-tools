package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Runs yt-dlp with a list of command line arguments. */
internal interface YtDlp {
    class Result(val succeeded: Boolean, val output: String, val errors: String)

    /** [onLine] receives standard output while it arrives, on a background thread. */
    suspend fun run(arguments: List<String>, onLine: (String) -> Unit = {}): Result
}

/** Sites covered by yt-dlp. Never passes accounts or cookies, and leaves protected formats out. */
internal class SiteExtractor(private val ytDlp: YtDlp, private val mux: MuxSupport) : Extractor {
    override suspend fun inspect(link: String): MediaCollection {
        val info = read(listOf("--flat-playlist", "--playlist-items", "1:${MAX_ITEMS + 1}"), link)
        if (info.text("_type") != "playlist") {
            val item = item(info, link, null)
            return MediaCollection(item.title, listOf(item))
        }
        val found = entries(info).filter { it.text("title") !in REMOVED }
        val items = found.take(MAX_ITEMS).mapIndexedNotNull { position, entry ->
            try {
                entry(entry, link, position + 1)
            } catch (e: EngineException) {
                if (found.size == 1) throw e
                null
            }
        }
        if (items.isEmpty()) throw EngineException(EngineError.NO_MEDIA)
        val title = info.text("title") ?: items.first().title
        val only = items.singleOrNull()?.let { resolve(it).copy(playlistIndex = null) }
        return MediaCollection(title, if (only != null) listOf(only) else items, found.size > MAX_ITEMS)
    }

    override suspend fun resolve(item: MediaItem): MediaItem {
        if (item.qualities.isNotEmpty()) return item
        val origin = item.origin as? Origin.Site ?: throw EngineException(EngineError.NO_MEDIA)
        val info = read(listOf("--playlist-items", "${origin.index ?: 1}"), origin.url)
        val media = if (info.text("_type") == "playlist") entries(info).firstOrNull() else info
        val full = item(media ?: throw EngineException(EngineError.NO_MEDIA), origin.url, origin.index)
        return full.copy(id = item.id, playlistIndex = item.playlistIndex, thumbnail = full.thumbnail ?: item.thumbnail, origin = origin)
    }

    private suspend fun read(options: List<String>, link: String): JSONObject {
        val result = ytDlp.run(COMMON + options + listOf("--dump-single-json", link))
        if (!result.succeeded) throw EngineException(errorOf(result.errors), "yt-dlp failed")
        return try {
            JSONObject(result.output.substring(result.output.indexOf('{').coerceAtLeast(0)))
        } catch (e: JSONException) {
            throw EngineException(EngineError.NO_MEDIA, "No result", e)
        }
    }

    /** Channels list their tabs as playlists inside a playlist. */
    private fun entries(list: JSONObject): List<JSONObject> =
        list.optJSONArray("entries").objects().flatMap { if (it.text("_type") == "playlist") entries(it) else listOf(it) }

    private fun entry(info: JSONObject, link: String, position: Int): MediaItem {
        val own = (info.text("url") ?: info.text("webpage_url"))?.let(Links::normalize)
        if (info.optJSONArray("formats") != null || own == null) {
            return item(info, link, info.number("playlist_index")?.toInt() ?: position).copy(playlistIndex = position)
        }
        return MediaItem(
            id = info.text("id") ?: NativeExtractor.itemId(own),
            title = info.text("title")?.trim() ?: "Video $position",
            source = info.text("channel") ?: info.text("uploader") ?: Links.host(own),
            url = own,
            thumbnail = thumbnail(info),
            durationSeconds = info.number("duration"),
            playlistIndex = position,
            origin = Origin.Site(own, null),
        )
    }

    private fun item(info: JSONObject, link: String, index: Int?): MediaItem {
        if (info.opt("is_live") == true || info.text("live_status") in LIVE) throw EngineException(EngineError.LIVE)
        val page = info.text("webpage_url")?.let(Links::normalize)?.takeIf { index == null } ?: link
        val origin = Origin.Site(link, index)
        return MediaItem(
            id = info.text("id") ?: NativeExtractor.itemId(link),
            title = info.text("title")?.trim() ?: Links.name(link) ?: Links.host(link),
            source = info.text("channel") ?: info.text("uploader") ?: Links.host(page),
            url = page,
            thumbnail = thumbnail(info),
            durationSeconds = info.number("duration"),
            playlistIndex = index,
            qualities = qualities(info, origin).ifEmpty { throw EngineException(EngineError.NO_MEDIA) },
            origin = origin,
        )
    }

    private fun thumbnail(info: JSONObject): String? =
        (info.text("thumbnail") ?: info.optJSONArray("thumbnails").objects().lastOrNull()?.text("url"))?.let(Links::normalize)

    /** yt-dlp lists formats from worst to best, so the last match is always its own preference. */
    private fun qualities(info: JSONObject, origin: Origin.Site): List<Quality> {
        val seconds = info.number("duration")
        val formats = (info.optJSONArray("formats")?.objects() ?: listOf(info)).mapNotNull { Format.read(it, seconds) }
        val sounds = formats.filter { !it.hasVideo }
        val videos = formats.filter { it.hasVideo }.mapNotNull { format ->
            val sound = if (format.hasAudio) null else sounds.lastOrNull { mux.container(format.video, it.audio) != null }
            if (!format.hasAudio && sound == null && sounds.isNotEmpty()) return@mapNotNull null
            val parts = listOfNotNull(format, sound)
            val container = if (sound == null) null else mux.container(format.video, sound.audio)
            Quality(
                id = parts.joinToString("+") { it.id },
                kind = Kind.VIDEO,
                label = Resolution.label(format.lines, format.fps) ?: "Original",
                height = format.lines,
                fps = format.fps,
                fileExtension = container?.extension ?: format.extension,
                codec = format.video?.label,
                bytes = total(parts),
                estimated = total(parts) != null && parts.any { it.estimated },
                plan = Plan.Site(origin.url, origin.index, parts.map { it.id }),
            )
        }
        val sound = sounds.lastOrNull { it.audio == Codec.AAC } ?: sounds.lastOrNull { it.audio == Codec.MP3 } ?: sounds.lastOrNull()
        val audio = sound?.let {
            Quality(
                id = it.id,
                kind = Kind.AUDIO,
                label = it.kbps?.let { rate -> "Audio $rate kbps" } ?: "Audio",
                fileExtension = if (it.extension == "mp4") "m4a" else it.extension,
                codec = it.audio?.label,
                bytes = it.bytes,
                estimated = it.bytes != null && it.estimated,
                plan = Plan.Site(origin.url, origin.index, listOf(it.id)),
            )
        }
        return Qualities.arrange(videos + listOfNotNull(audio))
    }

    /** A stream's bitrate usually covers its separate sound, so sound of unknown size doesn't hide the estimate. */
    private fun total(parts: List<Format>): Long? = parts.first().bytes?.let { video -> video + parts.drop(1).sumOf { it.bytes ?: 0 } }

    private class Format(
        val id: String, val extension: String, val hasVideo: Boolean, val hasAudio: Boolean,
        val video: Codec?, val audio: Codec?, val lines: Int?, val fps: Double?, val kbps: Int?,
        val bytes: Long?, val estimated: Boolean,
    ) {
        companion object {
            fun read(json: JSONObject, seconds: Double?): Format? {
                val id = json.text("format_id") ?: return null
                val extension = json.text("ext") ?: "mp4"
                val video = json.text("vcodec")
                val audio = json.text("acodec")
                if (json.opt("has_drm") == true || extension in NOT_MEDIA || video == "none" && audio == "none") return null
                if ((json.text("protocol") ?: "https").split('+').any { it !in PROTOCOLS }) return null
                val hasVideo = video != "none" && (video != null || MediaTypes.kindOf(extension) != Kind.AUDIO)
                val exact = json.number("filesize")?.toLong()?.takeIf { it > 0 }
                val rate = json.number("tbr")
                val guess = json.number("filesize_approx")?.toLong()?.takeIf { it > 0 }
                    ?: if (rate != null && seconds != null) (rate * 125 * seconds).toLong().takeIf { it > 0 } else null
                return Format(
                    id = id, extension = extension, hasVideo = hasVideo, hasAudio = audio != "none",
                    video = Codec.of(video), audio = Codec.of(audio),
                    lines = Resolution.lines(json.number("width")?.toInt(), json.number("height")?.toInt()),
                    fps = json.number("fps"), kbps = (json.number("abr") ?: rate)?.toInt()?.takeIf { it > 0 },
                    bytes = exact ?: guess, estimated = exact == null,
                )
            }
        }
    }

    companion object {
        const val PROGRESS = "pocket-progress|"
        const val SAVED = "pocket-saved|"
        private const val MAX_ITEMS = NativeExtractor.MAX_ITEMS
        private val LIVE = setOf("is_live", "is_upcoming", "post_live")
        private val REMOVED = setOf("[Private video]", "[Deleted video]")
        private val NOT_MEDIA = setOf("mhtml", "jpg", "jpeg", "png", "webp", "gif", "json", "vtt", "srt")
        private val PROTOCOLS = setOf("http", "https", "m3u8", "m3u8_native", "http_dash_segments", "http_dash_segments_generator")

        /** Reads no config files, cookies or accounts, and never spoofs a location. */
        private val COMMON = listOf(
            "--ignore-config", "--no-cookies", "--no-cookies-from-browser", "--no-remote-components", "--xff", "never",
            "--no-playlist", "--no-warnings", "--socket-timeout", "20", "--extractor-retries", "2",
        )

        fun downloadArguments(plan: Plan.Site, folder: File, limit: Long? = null): List<String> = COMMON +
            (if (limit == null) emptyList() else listOf("--max-filesize", limit.toString())) + listOf(
            "--playlist-items", "${plan.index ?: 1}", "--format", plan.formats.joinToString(","),
            "--paths", folder.path, "--output", "%(format_id)s.%(ext)s", "--restrict-filenames",
            // The native HLS reader needs no ffmpeg, and PlatformMuxer does the rewrapping.
            "--downloader", "m3u8:native", "--fixup", "never", "--concurrent-fragments", "3",
            "--retries", "5", "--fragment-retries", "5", "--no-mtime", "--no-simulate",
            "--newline", "--progress", "--progress-delta", "0.5",
            "--progress-template", "download:$PROGRESS%(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
                "%(progress.total_bytes_estimate)s|%(info.format_id)s",
            "--print", "after_move:$SAVED%(format_id)s|%(filepath)s", plan.url,
        )

        fun errorOf(output: String): EngineError {
            val message = output.lines().lastOrNull { it.startsWith("ERROR:") } ?: output
            // The link itself could contain words like "live" or "login".
            val words = link.replace(message, " ")
            return rules.firstOrNull { it.first.containsMatchIn(words) }?.second ?: EngineError.UNKNOWN
        }

        private val link = Regex("https?://\\S+")
        private val rules = listOf(
            "Unsupported URL|not currently live|No video formats found|no (?:video|media) (?:in|could|was)" to EngineError.NO_MEDIA,
            "\\bDRM\\b" to EngineError.PROTECTED,
            "No space left|larger than max-filesize|larger than allowed" to EngineError.NO_SPACE,
            "not a bot|HTTP Error 403|Forbidden" to EngineError.REFUSED,
            "HTTP Error 429|Too Many Requests|rate.?limit" to EngineError.RATE_LIMITED,
            "geo.?restrict|(?:in|from) your (?:country|location|region)|HTTP Error 451" to EngineError.REGION_BLOCKED,
            "live event|is live\\b|Premieres in|not (?:yet )?started|will begin|upcoming" to EngineError.LIVE,
            "sign in|log.?in|registered users|cookies|account|password|private video|members.only|subscri|premium|HTTP Error 401" to
                EngineError.SIGN_IN_REQUIRED,
            "Requested format is not available|HTTP Error 4(?:04|10)|unavailable|removed|no longer|does ?n[o']t exist|not found|deleted" to
                EngineError.NOT_FOUND,
            "HTTP Error 5\\d\\d" to EngineError.SITE_ERROR,
            "timed out|timeout" to EngineError.TIMEOUT,
            "resolve|name resolution|No address associated|getaddrinfo" to EngineError.SITE_NOT_FOUND,
            "CERTIFICATE|\\bSSL" to EngineError.INSECURE,
            "Connection|unreachable|Remote end closed|IncompleteRead|TransportError|Unable to download|urlopen|bytes read" to
                EngineError.CONNECTION,
            "Unable to extract|report this issue|latest version|Failed to parse" to EngineError.SITE_CHANGED,
        ).map { (pattern, error) -> Regex(pattern, RegexOption.IGNORE_CASE) to error }
    }
}

private fun JSONObject.text(name: String): String? = (opt(name) as? String)?.takeIf { it.isNotBlank() }

private fun JSONObject.number(name: String): Double? = (opt(name) as? Number)?.toDouble()

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? JSONObject }
