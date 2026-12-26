package dev.dheeraj.pocket.download.engine

/** Tries the cheap native read first, then yt-dlp when it is packaged. */
internal class LinkExtractor(private val native: NativeExtractor, private val site: SiteExtractor?) : Extractor {
    override suspend fun inspect(link: String): MediaCollection {
        val opened = try {
            native.open(MediaSource(link))
        } catch (e: EngineException) {
            // Some sites refuse a plain request but work through their yt-dlp extractor.
            if (site == null || e.error in FINAL) throw e
            return site.inspect(link)
        }
        return when (opened) {
            is NativeExtractor.Opened.Media -> native.file(link, opened)
            is NativeExtractor.Opened.Page -> page(link, opened)
        }
    }

    override suspend fun resolve(item: MediaItem): MediaItem = when (item.origin) {
        is Origin.Site -> (site ?: throw EngineException(EngineError.NEEDS_FULL_EDITION)).resolve(item)
        else -> native.resolve(item)
    }

    private suspend fun page(link: String, page: NativeExtractor.Opened.Page): MediaCollection {
        if (site == null) return native.scan(link, page) ?: throw EngineException(EngineError.NEEDS_FULL_EDITION)
        return try {
            site.inspect(link)
        } catch (e: EngineException) {
            // A sign-in wall or a protected video is an answer. The page's own tags would only find trailers and ads.
            if (e.error !in INCONCLUSIVE) throw e
            native.scan(link, page) ?: throw e
        }
    }

    private companion object {
        val FINAL = setOf(EngineError.OFFLINE, EngineError.SITE_NOT_FOUND, EngineError.TIMEOUT, EngineError.PROTECTED, EngineError.LIVE)
        val INCONCLUSIVE = setOf(EngineError.NO_MEDIA, EngineError.UNKNOWN, EngineError.SITE_CHANGED, EngineError.UNSUPPORTED)
    }
}
