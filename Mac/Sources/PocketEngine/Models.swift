import Foundation

public struct MediaCollection: Hashable, Sendable {
    public let title: String
    public let items: [MediaItem]
    public let hasMore: Bool

    public init(title: String, items: [MediaItem], hasMore: Bool) {
        self.title = title
        self.items = items
        self.hasMore = hasMore
    }
}

public struct MediaItem: Identifiable, Hashable, Sendable {
    public package(set) var id: String
    public let title: String
    public let source: String
    /// Retain the page and its playlist position. Direct stream URLs can expire.
    public let url: URL
    public let thumbnail: URL?
    public let duration: Double?
    public let playlistIndex: Int?
    public let qualities: [Quality]

    // Only used between inspection and resolution of a sparse direct-file result.
    var probeURL: URL?
    /// An in-memory, direct HTTP source for a still when a site omits cover art.
    package var previewMediaURL: URL?
    var sourceID: String?

    public init(id: String, title: String, source: String, url: URL, thumbnail: URL?,
                duration: Double?, playlistIndex: Int?, qualities: [Quality]) {
        self.id = id
        self.title = title
        self.source = source
        self.url = url
        self.thumbnail = thumbnail
        self.duration = duration
        self.playlistIndex = playlistIndex
        self.qualities = qualities
    }
}

public struct Quality: Identifiable, Hashable, Sendable {
    public enum Kind: Hashable, Sendable { case video, audio }

    public let id: String
    public let kind: Kind
    public let label: String
    public let height: Int?
    public let fps: Double?
    public let fileExtension: String
    public let codec: String?
    public let bytes: Int64?
    public let estimated: Bool
    public internal(set) var audioBitrate: Double?

    // Only an inspected format may become a command argument. UI labels are never selectors.
    var plan: FormatPlan?

    public init(id: String, kind: Kind, label: String, height: Int?, fps: Double?,
                fileExtension: String, codec: String?, bytes: Int64?, estimated: Bool, audioBitrate: Double? = nil) {
        self.id = id
        self.kind = kind
        self.label = label
        self.height = height
        self.fps = fps
        self.fileExtension = fileExtension
        self.codec = codec
        self.bytes = bytes
        self.estimated = estimated
        self.audioBitrate = audioBitrate
    }
}

struct FormatPlan: Hashable, Sendable {
    let trackIDs: [String]
    let sizes: [Int64?]
    let extractAudio: Bool

    var requiresFFmpeg: Bool { extractAudio || trackIDs.count > 1 }
}

public struct TransferProgress: Hashable, Sendable {
    public enum Stage: Hashable, Sendable { case downloading, processing }

    public let stage: Stage
    public let fraction: Double?
    public let downloadedBytes: Int64?
    public let totalBytes: Int64?
    public let bytesPerSecond: Double?
    public let eta: Double?

    public init(stage: Stage, fraction: Double?, downloadedBytes: Int64?, totalBytes: Int64?,
                bytesPerSecond: Double?, eta: Double?) {
        self.stage = stage
        self.fraction = fraction
        self.downloadedBytes = downloadedBytes
        self.totalBytes = totalBytes
        self.bytesPerSecond = bytesPerSecond
        self.eta = eta
    }
}

public enum EngineError: Error, LocalizedError, Equatable, Sendable {
    case invalidURL, missingYTDLP, missingFFmpeg, launchFailed, timedOut, tooLarge
    case protectedContent, liveStream, privateContent, unsupported, noMedia
    case sourceChanged, missingAudio, network, rateLimited, storageFull, folderUnavailable
    case metadata, transfer, processing, missingOutput

    public var errorDescription: String? {
        switch self {
        case .invalidURL: "Paste a complete http or https link without a username or password."
        case .missingYTDLP: "Install yt-dlp with Homebrew, then try again."
        case .missingFFmpeg: "Install FFmpeg with Homebrew to merge tracks or extract audio."
        case .launchFailed: "Couldn’t start the media tools. Check the Homebrew installation."
        case .timedOut: "The site took too long to respond. Try again."
        case .tooLarge: "This page has too much metadata. Try a link to an individual video."
        case .protectedContent: "This video is protected and can’t be saved."
        case .liveStream: "This stream hasn’t ended yet. Try again after it finishes."
        case .privateContent: "This site requires access. Try a public video link."
        case .unsupported: "No supported video found. Try a direct video link or update yt-dlp."
        case .noMedia: "No downloadable videos or audio found on this page."
        case .sourceChanged: "This video or quality has changed. Check the link again."
        case .missingAudio: "This video has no audio track."
        case .network: "Couldn’t reach the site. Check your connection and try again."
        case .rateLimited: "This site is limiting requests. Try again later."
        case .storageFull: "There isn’t enough free space to save this file."
        case .folderUnavailable: "Choose a writable folder for your download."
        case .metadata: "Couldn’t read this page. Try another link or update yt-dlp."
        case .transfer: "The download stopped. Try again or choose another quality."
        case .processing: "Couldn’t finish the media file. Check FFmpeg or try another quality."
        case .missingOutput: "The download ended without a usable media file. Check the link again."
        }
    }

    /// Never forward raw extractor errors, which can include signed URLs or page contents.
    static func classify(_ diagnostic: String, fallback: EngineError) -> EngineError {
        let text = diagnostic.lowercased()
        func mentions(_ parts: String...) -> Bool { parts.contains { text.contains($0) } }
        if mentions("no such option", "unrecognized option", "unknown option") { return .launchFailed }
        if mentions("no space left", "disk full", "disk quota") { return .storageFull }
        if mentions("permission denied", "read-only file system", "operation not permitted") { return .folderUnavailable }
        if mentions("drm", "encrypted media", "protected content") { return .protectedContent }
        if mentions("http error 429", "429:", "too many requests", "rate limited") { return .rateLimited }
        if mentions("timed out", "timeout") { return .timedOut }
        if mentions("sign in", "private video", "members-only", "login", "403: forbidden", "401:") { return .privateContent }
        if mentions("upcoming", "live event will begin", "premieres in") { return .liveStream }
        if mentions("unsupported url", "not a valid url") { return .unsupported }
        if mentions("requested format is not available", "404: not found", "video unavailable") { return .sourceChanged }
        if mentions("no video formats", "no suitable formats", "no videos found", "no media") { return .noMedia }
        if mentions("connection", "network is unreachable", "name resolution", "nodename nor servname",
                    "getaddrinfo", "certificate_verify_failed", "remote end closed") { return .network }
        if mentions("ffmpeg not found", "ffprobe not found", "ffmpeg is not installed", "ffmpeg and ffprobe not found") {
            return .missingFFmpeg
        }
        if mentions("does not contain any stream", "no audio stream", "no audio codec", "unable to obtain file audio codec") {
            return .missingAudio
        }
        if mentions("ffmpeg", "postprocessing") { return .processing }
        return fallback
    }
}
