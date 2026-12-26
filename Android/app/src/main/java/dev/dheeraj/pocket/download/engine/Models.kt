package dev.dheeraj.pocket.download.engine

/** What a link contains. [hasMore] is true when the page lists more items than the engine reads. */
data class MediaCollection(
    val title: String,
    val items: List<MediaItem>,
    val hasMore: Boolean = false,
)

data class MediaItem(
    val id: String,
    val title: String,
    /** Display host or uploader. */
    val source: String,
    /** The page this item came from. */
    val url: String,
    val thumbnail: String? = null,
    val durationSeconds: Double? = null,
    /** One-based position on the page, null for a single item. */
    val playlistIndex: Int? = null,
    /** Empty until [DownloadEngine.resolve] on pages with several items. */
    val qualities: List<Quality> = emptyList(),
    /** Where the engine reads this item from. Opaque to callers. */
    val origin: Origin? = null,
) {
    /** The best video up to 1080p, else the smallest video, else the audio. */
    val defaultQuality: Quality?
        get() {
            val videos = qualities.filter { it.kind == Quality.Kind.VIDEO }
            return videos.lastOrNull { (it.height ?: 0) <= 1080 } ?: videos.firstOrNull() ?: qualities.lastOrNull()
        }
}

data class Quality(
    val id: String,
    val kind: Kind,
    /** "1080p", "720p60", "Original" or "Audio 128 kbps". */
    val label: String,
    /** Resolution class as in the label, so 1080 for a vertical 1080x1920 video. */
    val height: Int? = null,
    val fps: Double? = null,
    /** Lowercase, as predicted. The saved file can differ if the site mislabels its media. */
    val fileExtension: String,
    /** "H.264", "VP9", "AAC". */
    val codec: String? = null,
    val bytes: Long? = null,
    /** True when [bytes] is computed from the bitrate instead of reported by the server. */
    val estimated: Boolean = false,
    /** How the engine fetches this choice. Opaque to callers. */
    val plan: Plan,
) {
    enum class Kind { VIDEO, AUDIO }

    /** An extracted soundtrack is smaller than the source file that must first arrive on disk. */
    internal val downloadBytes: Long? get() = (plan as? Plan.File)?.sourceBytes ?: bytes
    internal val workingBytes: Long get() {
        val source = downloadBytes?.coerceAtLeast(0L) ?: return 0
        return if (estimated) source else source.coerceAtMost(Long.MAX_VALUE / 2) * 2
    }
}

/** Where an item's media is read from. */
sealed interface Origin {
    data class Media(val sources: List<MediaSource>) : Origin
    data class Site(val url: String, val index: Int?) : Origin
}

data class MediaSource(
    val url: String,
    val referer: String? = null,
    val label: String? = null,
    val height: Int? = null,
)

/** How the bytes of a [Quality] are fetched. */
sealed interface Plan {
    data class File(
        val url: String, val referer: String?, val extractAudio: Boolean = false, val sourceBytes: Long? = null,
    ) : Plan
    data class Hls(val video: String?, val audio: String?, val referer: String?) : Plan
    data class Dash(val manifest: String, val video: String?, val audio: String?, val referer: String?) : Plan
    data class Site(val url: String, val index: Int?, val formats: List<String>) : Plan
}

enum class DownloadState {
    QUEUED, WAITING_FOR_NETWORK, RUNNING, COMPLETED, FAILED, CANCELLED;

    val isActive: Boolean get() = this == QUEUED || this == WAITING_FOR_NETWORK || this == RUNNING
}

data class TransferProgress(
    val stage: Stage,
    /** 0 to 1, null when the size is unknown. */
    val fraction: Float? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val bytesPerSecond: Long? = null,
    val etaSeconds: Long? = null,
) {
    enum class Stage { PREPARING, DOWNLOADING, PROCESSING }
}

data class DownloadRecord(
    val id: String,
    val title: String,
    val source: String,
    val pageUrl: String,
    val thumbnail: String?,
    val kind: Quality.Kind,
    val qualityLabel: String,
    val fileExtension: String,
    val state: DownloadState,
    /** Only while running. */
    val progress: TransferProgress? = null,
    /** Final name in Downloads/Pocket. */
    val fileName: String? = null,
    /** Set when completed. */
    val contentUri: String? = null,
    /** Final size when completed. */
    val bytes: Long? = null,
    /** Set when failed. */
    val error: EngineError? = null,
    val createdAt: Long,
    val finishedAt: Long? = null,
)

/** Every way the engine can fail. [message] is short and safe to show. */
enum class EngineError(val message: String) {
    INVALID_LINK("That doesn't look like a web link."),
    OFFLINE("You're offline. Connect to the internet and try again."),
    SITE_NOT_FOUND("That site couldn't be found. Check the link."),
    TIMEOUT("The site took too long to respond. Try again."),
    CONNECTION("The connection dropped. Try again."),
    INSECURE("A secure connection to this site isn't possible."),
    SIGN_IN_REQUIRED("This needs an account, so it can't be saved."),
    REFUSED("The site refused the request."),
    NOT_FOUND("This page or file is no longer there."),
    RATE_LIMITED("The site is getting too many requests. Try again later."),
    SITE_ERROR("The site has a problem right now. Try again later."),
    SITE_CHANGED("This site has changed. It should work again after a Pocket update."),
    REGION_BLOCKED("This isn't available in your region."),
    PROTECTED("This is copy protected, so it can't be saved."),
    LIVE("Live streams can't be saved until they end."),
    NO_MEDIA("No video or audio was found on this page."),
    NEEDS_FULL_EDITION("No video was found here. The full version of Pocket supports more sites."),
    UNSUPPORTED("This kind of stream isn't supported."),
    NO_SPACE("Not enough phone space or Pocket’s 3 GB temporary limit was reached. Try a smaller download."),
    STORAGE_PERMISSION("Allow storage access to save files."),
    STORAGE("The file couldn't be saved to Downloads."),
    COMBINE_FAILED("This phone couldn't join the video and sound. Try another quality."),
    INTERRUPTED("The download was interrupted. Retry to continue."),
    UNKNOWN("Something went wrong. Try again."),
}

/** [detail] is technical and may contain a link, so keep it out of the UI and shared logs. */
class EngineException(
    val error: EngineError,
    val detail: String? = null,
    cause: Throwable? = null,
) : Exception(error.message, cause)
