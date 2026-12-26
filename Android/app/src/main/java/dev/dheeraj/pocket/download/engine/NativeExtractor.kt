package dev.dheeraj.pocket.download.engine

import dev.dheeraj.pocket.download.engine.Quality.Kind
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal interface Extractor {
    suspend fun inspect(link: String): MediaCollection

    /** Fills in the qualities of an item from a page with several items. */
    suspend fun resolve(item: MediaItem): MediaItem
}

/** Media files, HLS and DASH manifests, and pages that declare their media in HTML. Needs no native code. */
internal class NativeExtractor(private val http: Http, private val mux: MuxSupport) : Extractor {
    sealed interface Opened {
        class Media(val qualities: List<Quality>, val name: String?, val seconds: Double?) : Opened
        class Page(val url: String, val html: String) : Opened
    }

    private sealed interface Raw {
        class File(
            val url: String, val extension: String, val bytes: Long?, val info: Mp4.Info?, val headerAt: Long?, val name: String?,
            val prefix: ByteArray?,
        ) : Raw
        class Manifest(val url: String, val text: String, val isHls: Boolean) : Raw
        class Page(val url: String, val html: String) : Raw
    }

    override suspend fun inspect(link: String): MediaCollection = when (val opened = open(MediaSource(link))) {
        is Opened.Media -> file(link, opened)
        is Opened.Page -> scan(link, opened) ?: throw EngineException(EngineError.NO_MEDIA)
    }

    override suspend fun resolve(item: MediaItem): MediaItem {
        if (item.qualities.isNotEmpty()) return item
        val sources = (item.origin as? Origin.Media)?.sources ?: throw EngineException(EngineError.NO_MEDIA)
        val results = coroutineScope {
            sources.take(MAX_SOURCES).map { source ->
                async {
                    try {
                        Result.success(open(source) as? Opened.Media)
                    } catch (e: EngineException) {
                        Result.failure(e)
                    }
                }
            }.awaitAll()
        }
        val found = results.mapNotNull { it.getOrNull() }
        val qualities = Qualities.arrange(found.flatMap { it.qualities })
        if (qualities.isEmpty()) {
            throw results.firstNotNullOfOrNull { it.exceptionOrNull() } ?: EngineException(EngineError.NO_MEDIA)
        }
        return item.copy(
            qualities = qualities,
            durationSeconds = item.durationSeconds ?: found.firstNotNullOfOrNull { it.seconds },
        )
    }

    fun file(link: String, media: Opened.Media): MediaCollection {
        val title = media.name ?: Links.host(link)
        val item = MediaItem(
            id = itemId(link), title = title, source = Links.host(link), url = link,
            durationSeconds = media.seconds, qualities = media.qualities, origin = Origin.Media(listOf(MediaSource(link))),
        )
        return MediaCollection(title, listOf(item))
    }

    /** Null when the page declares no media. */
    suspend fun scan(link: String, page: Opened.Page): MediaCollection? {
        val scan = Html(page.html, page.url).scan()
        val found = scan.items.ifEmpty { fromFrames(page.url, scan.frames) }
        if (found.isEmpty()) return null
        val ids = mutableSetOf<String>()
        val items = found.take(MAX_ITEMS).mapIndexed { index, media ->
            val alone = found.size == 1
            val base = itemId(media.sources.first().url)
            val id = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first(ids::add)
            MediaItem(
                id = id,
                title = media.title ?: scan.title?.takeIf { alone }?.let(Html::plain)?.takeIf { it.isNotEmpty() }
                    ?: Links.name(media.sources.first().url) ?: "Video ${index + 1}",
                source = Links.host(link),
                url = link,
                thumbnail = media.thumbnail,
                durationSeconds = media.seconds,
                playlistIndex = if (alone) null else index + 1,
                origin = Origin.Media(media.sources),
            )
        }
        val title = scan.title?.let(Html::plain)?.takeIf { it.isNotEmpty() } ?: Links.host(link)
        return MediaCollection(title, if (items.size == 1) listOf(resolve(items.first())) else items, found.size > MAX_ITEMS)
    }

    private suspend fun fromFrames(page: String, frames: List<String>): List<FoundMedia> {
        for (frame in frames.take(MAX_FRAMES)) {
            val opened = try {
                open(MediaSource(frame, Links.refererFor(page, frame)))
            } catch (_: EngineException) {
                continue
            }
            if (opened is Opened.Page) Html(opened.html, opened.url).scan().items.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    suspend fun open(source: MediaSource): Opened {
        val raw = http.get(source.url, source.referer) { classify(it) }
        return when (raw) {
            is Raw.Page -> Opened.Page(raw.url, raw.html)
            is Raw.Manifest -> if (raw.isHls) hls(raw, source) else dash(raw, source)
            is Raw.File -> file(raw, source)
        }
    }

    private fun classify(reply: Http.Reply): Raw {
        val head = reply.peek(1024)
        val start = String(head, Charsets.ISO_8859_1).removePrefix("\u00EF\u00BB\u00BF").trimStart()
        val sniffed = MediaTypes.sniff(head)
        val name = fileName(reply.header("Content-Disposition"))
        val extension = sniffed ?: MediaTypes.extensionOf(reply.mime)
            ?: listOf(name?.substringAfterLast('.', "")?.lowercase(), Links.extension(reply.url)).firstOrNull { MediaTypes.kindOf(it) != null }
        return when {
            start.startsWith("#EXTM3U") -> Raw.Manifest(reply.url, reply.text(), isHls = true)
            "<MPD" in start || start.startsWith("<") && MediaTypes.isDash(reply.mime, reply.url) ->
                Raw.Manifest(reply.url, reply.text(), isHls = false)
            sniffed == null && (reply.mime == "text/html" || reply.mime == "application/xhtml+xml" || start.startsWith("<")) ->
                Raw.Page(reply.url, reply.text())
            extension != null -> {
                val prefix = if (extension in MP4_FAMILY) reply.peek(HEADER_BYTES) else null
                val lookup = prefix?.let(Mp4::look)
                val ranged = reply.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                Raw.File(reply.url, extension, reply.length, lookup?.info, lookup?.headerAt?.takeIf { ranged }, name, prefix)
            }
            else -> throw EngineException(EngineError.NO_MEDIA, "Not media: ${reply.mime}")
        }
    }

    private suspend fun file(raw: Raw.File, source: MediaSource): Opened.Media {
        val tail = raw.headerAt?.takeIf { it in 0 until (raw.bytes ?: 0L) }?.let { header(raw.url, source.referer, it) }
        val info = raw.info ?: tail?.let(Mp4::header)
        val soundOnly = info != null && info.video == null && info.height == null && info.audio != null
        val extension = if (soundOnly && raw.extension == "mp4") "m4a" else raw.extension
        val kind = MediaTypes.kindOf(extension) ?: Kind.VIDEO
        val lines = Resolution.lines(info?.width, info?.height) ?: source.height
        val plan = Plan.File(source.url, source.referer)
        val hasPicture = kind == Kind.VIDEO && (info?.video?.isVideo == true || info?.height != null)
        if (hasPicture && raw.prefix != null && raw.bytes != null && raw.bytes >= raw.prefix.size) {
            MovieProbe.remember(plan, MovieProbe(raw.bytes, raw.prefix, raw.headerAt, tail))
        }
        val quality = Quality(
            id = listOfNotNull("file", extension, lines).joinToString("-"),
            kind = kind,
            label = if (kind == Kind.AUDIO) audioLabel(raw.bytes, info?.seconds) else Resolution.label(lines, null) ?: "Original",
            height = lines.takeIf { kind == Kind.VIDEO },
            fileExtension = extension,
            codec = (info?.video ?: info?.audio)?.label,
            bytes = raw.bytes,
            plan = plan,
        )
        val options = if (hasPicture && info.audio == Codec.AAC) {
            val audio = Quality(
                id = "file-m4a-audio", kind = Kind.AUDIO, label = "Audio", fileExtension = "m4a",
                codec = Codec.AAC.label, plan = plan.copy(extractAudio = true, sourceBytes = raw.bytes),
            )
            listOf(quality, audio)
        } else listOf(quality)
        return Opened.Media(options, raw.name?.substringBeforeLast('.') ?: Links.name(source.url), info?.seconds)
    }

    /** A failed range read can still leave us with a downloadable original. */
    private suspend fun header(url: String, referer: String?, at: Long): ByteArray? = try {
        http.get(url, referer, mapOf("Range" to "bytes=$at-${at + HEADER_BYTES - 1}"), accept = { it == 206 }) {
            it.peek(HEADER_BYTES)
        }
    } catch (_: EngineException) {
        null
    }

    private suspend fun hls(raw: Raw.Manifest, source: MediaSource): Opened.Media {
        val name = Links.name(source.url)
        if (!Hls.isMaster(raw.text)) {
            val media = Hls.media(raw.text, raw.url)
            val sample = sample(media.pieces.first { it.seconds > 0 }, source.referer)
            val soundOnly = sample?.second in SOUND
            val bytes = sample?.first?.let { it * media.seconds }?.toLong()
            val quality = Quality(
                id = "hls", kind = if (soundOnly) Kind.AUDIO else Kind.VIDEO,
                label = if (soundOnly) "Audio" else Resolution.label(source.height, null) ?: "Original",
                height = source.height.takeIf { !soundOnly }, fileExtension = if (soundOnly) "m4a" else "mp4",
                bytes = bytes, estimated = bytes != null,
                plan = if (soundOnly) Plan.Hls(null, source.url, source.referer) else Plan.Hls(source.url, null, source.referer),
            )
            return Opened.Media(listOf(quality), name, media.seconds)
        }
        val master = Hls.master(raw.text, raw.url)
        // Opening one playlist now reports protected and live streams before the user picks a quality.
        val probe = master.variants.maxBy { it.bandwidth ?: 0 }.url
        val seconds = Hls.media(http.text(probe, source.referer), probe).seconds
        val qualities = master.variants.mapNotNull { variant ->
            val sound = variant.audioGroup?.let { master.audio[it] }
            val bytes = variant.bandwidth?.let { (it * seconds / 8).toLong() }
            if (variant.audioOnly) return@mapNotNull audio("hls-audio", variant.audio, variant.bandwidth, seconds, Plan.Hls(null, variant.url, source.referer))
            val container = mux.container(variant.video, variant.audio) ?: return@mapNotNull null
            val lines = Resolution.lines(variant.width, variant.height)
            Quality(
                id = listOfNotNull("hls", lines, variant.bandwidth).joinToString("-"),
                kind = Kind.VIDEO, label = Resolution.label(lines, variant.fps) ?: "Original", height = lines, fps = variant.fps,
                fileExtension = container.extension, codec = variant.video?.label, bytes = bytes, estimated = bytes != null,
                plan = Plan.Hls(variant.url, sound, source.referer),
            )
        } + listOfNotNull(master.audio.values.firstOrNull()?.let { audio("hls-audio", null, null, seconds, Plan.Hls(null, it, source.referer)) })
        if (qualities.isEmpty()) throw EngineException(EngineError.UNSUPPORTED)
        return Opened.Media(Qualities.arrange(qualities), name, seconds)
    }

    private fun dash(raw: Raw.Manifest, source: MediaSource): Opened.Media {
        val manifest = Dash.parse(raw.text, raw.url)
        val (videos, sounds) = manifest.tracks.partition { it.isVideo }
        val seconds = manifest.seconds
        val qualities = videos.mapNotNull { video ->
            val sound = sounds.filter { mux.container(video.codec, it.codec) != null }.maxByOrNull { it.bandwidth ?: 0 }
            if (sound == null && sounds.isNotEmpty()) return@mapNotNull null
            val container = mux.container(video.codec, sound?.codec) ?: return@mapNotNull null
            val lines = Resolution.lines(video.width, video.height)
            val bytes = if (seconds != null && video.bandwidth != null) ((video.bandwidth + (sound?.bandwidth ?: 0)) * seconds / 8).toLong() else null
            Quality(
                id = "dash-${video.id}", kind = Kind.VIDEO, label = Resolution.label(lines, video.fps) ?: "Original",
                height = lines, fps = video.fps, fileExtension = container.extension, codec = video.codec?.label,
                bytes = bytes, estimated = bytes != null, plan = Plan.Dash(source.url, video.id, sound?.id, source.referer),
            )
        } + listOfNotNull((sounds.filter { it.codec == Codec.AAC }.ifEmpty { sounds }).maxByOrNull { it.bandwidth ?: 0 }?.let {
            audio("dash-${it.id}", it.codec, it.bandwidth, seconds, Plan.Dash(source.url, null, it.id, source.referer))
        })
        if (qualities.isEmpty()) throw EngineException(EngineError.UNSUPPORTED)
        return Opened.Media(Qualities.arrange(qualities), Links.name(source.url), seconds)
    }

    private fun audio(id: String, codec: Codec?, bandwidth: Long?, seconds: Double?, plan: Plan): Quality {
        val bytes = if (bandwidth != null && seconds != null) (bandwidth * seconds / 8).toLong() else null
        return Quality(
            id = id, kind = Kind.AUDIO, label = if (bandwidth != null) "Audio ${bandwidth / 1000} kbps" else "Audio",
            fileExtension = if (codec == Codec.OPUS || codec == Codec.VORBIS) "webm" else "m4a",
            codec = codec?.label, bytes = bytes, estimated = bytes != null, plan = plan,
        )
    }

    /** Bytes per second and container of one segment, for playlists that don't state a bitrate. */
    private suspend fun sample(piece: Piece, referer: String?): Pair<Double, String?>? = try {
        val range = piece.length?.let { mapOf("Range" to "bytes=${piece.offset}-${(piece.offset ?: 0) + it - 1}") }.orEmpty()
        http.get(piece.url, referer, range) { reply ->
            val size = piece.length ?: reply.length
            size?.let { it / piece.seconds to MediaTypes.sniff(reply.peek(1024)) }
        }
    } catch (_: EngineException) {
        null
    }

    private fun audioLabel(bytes: Long?, seconds: Double?): String =
        if (bytes != null && seconds != null) "Audio ${(bytes * 8 / seconds / 1000).toInt()} kbps" else "Audio"

    private fun fileName(disposition: String?): String? {
        val encoded = encodedName.find(disposition ?: return null)?.groupValues?.get(1)
        val name = encoded?.let { Links.name("https://name/$it") } ?: plainName.find(disposition)?.groupValues?.get(1)
        return name?.substringAfterLast('/')?.substringAfterLast('\\')?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val MAX_ITEMS = 100
        private const val MAX_SOURCES = 8
        private const val MAX_FRAMES = 3
        private const val HEADER_BYTES = 128 * 1024
        private val MP4_FAMILY = setOf("mp4", "m4v", "mov", "m4a", "3gp")
        private val SOUND = setOf("aac", "mp3", "m4a")
        private val encodedName = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE)
        private val plainName = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE)

        /** Signed links change their query on every visit, so it only counts when the path says nothing. */
        fun itemId(url: String): String {
            val key = if (MediaTypes.looksPlayable(null, url)) Links.withoutQuery(url) else url
            return MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
