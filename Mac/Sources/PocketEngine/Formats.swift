import Foundation

/// Only these extensions can be handed to Finder. In particular, a direct link to
/// an archive, application or shell script must never look like a video download.
enum MediaExtensions {
    static let audio: Set<String> = ["m4a", "mp3", "aac", "ogg", "oga", "opus", "wav", "flac", "alac", "weba", "aiff", "mka", "wma"]
    static let video: Set<String> = ["mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "3g2", "ts", "mts", "m2ts",
                                     "mpeg", "mpg", "flv", "wmv", "ogv", "f4v", "asf", "mxf"]
    static func accepts(_ ext: String) -> Bool { audio.contains(ext) || video.contains(ext) }
}

/// Numeric fields can be missing, strings, or numbers across different extractors.
extension KeyedDecodingContainer {
    func text(_ key: Key) -> String? {
        if let text = try? decode(String.self, forKey: key) {
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        }
        if let id = try? decode(Int64.self, forKey: key) { return String(id) }
        return nil
    }

    func number(_ key: Key) -> Double? {
        guard let n = (try? decode(Double.self, forKey: key)) ?? text(key).flatMap(Double.init),
              n.isFinite, n > 0, n < 1e17 else { return nil }
        return n
    }

    func flag(_ key: Key) -> Bool {
        (try? decode(Bool.self, forKey: key)) ?? ["1", "true", "yes", "maybe"].contains(text(key)?.lowercased())
    }
}

struct MediaFormat: Decodable {
    let id: String
    let ext: String
    let videoCodec: String?
    let audioCodec: String?
    let fps: Double?
    let height: Int?
    let bandwidth: Double?
    let audioRate: Double?
    let size: Int64?
    let approximateSize: Int64?
    let url: URL?
    let isProtected: Bool
    let isDirect: Bool
    let languagePreference: Double

    enum Field: String, CodingKey {
        case format_id, ext, vcodec, acodec, width, height, fps, tbr, vbr, abr, filesize
        case filesize_approx, url, has_drm, `protocol`, language_preference
    }

    init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: Field.self)
        id = box.text(.format_id) ?? ""
        ext = box.text(.ext)?.lowercased() ?? ""
        videoCodec = box.text(.vcodec)?.lowercased()
        audioCodec = box.text(.acodec)?.lowercased()
        let width = box.number(.width)
        height = box.number(.height).flatMap { h in
            let resolution = min(width ?? h, h)
            return (1...65_535).contains(resolution) ? Int(resolution) : nil
        }
        fps = box.number(.fps).flatMap { $0 <= 1_000 ? $0 : nil }
        audioRate = box.number(.abr)
        bandwidth = box.number(.tbr) ?? box.number(.vbr) ?? audioRate
        size = box.number(.filesize).map { Int64($0) }
        approximateSize = box.number(.filesize_approx).map { Int64($0) }
        url = box.text(.url).flatMap { try? Downloader.validatedURL($0) }
        isProtected = box.flag(.has_drm)
        isDirect = ["http", "https"].contains(box.text(.protocol))
        let preference = try? box.decode(Double.self, forKey: .language_preference)
        languagePreference = preference.flatMap { $0.isFinite ? $0 : nil } ?? -1
    }

    var playable: Bool {
        !isProtected && MediaExtensions.accepts(ext) && isSafeID && (hasVideo || hasAudio)
    }

    var hasVideo: Bool { videoCodec != "none" && !MediaExtensions.audio.contains(ext) }
    var hasAudio: Bool { audioCodec != "none" }

    /// Exact-match filters are quoted so numeric IDs like "0" stay strings.
    private var isSafeID: Bool {
        !id.isEmpty && id.utf8.count <= 256 && id.utf8.allSatisfy {
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
                || $0 == 45 || $0 == 46 || $0 == 95
        }
    }

    func bytes(duration: Double?) -> Int64? {
        size ?? approximateSize ?? Self.estimate(kbps: bandwidth, duration: duration)
    }

    static func estimate(kbps: Double?, duration: Double?) -> Int64? {
        guard let kbps, let duration else { return nil }
        let bytes = kbps * duration * 125
        guard bytes >= 1, bytes < 1e17 else { return nil }
        return Int64(bytes.rounded())
    }

    static func codecLabel(_ codec: String?) -> String? {
        guard let codec, codec != "none", codec != "unknown" else { return nil }
        switch codec.lowercased().split(separator: ".").first {
        case "h264", "avc", "avc1", "avc3": return "H.264"
        case "h265", "hev1", "hvc1", "hevc": return "HEVC"
        case "av01", "av1": return "AV1"
        case "vp09", "vp9": return "VP9"
        case "vp08", "vp8": return "VP8"
        case "mp4a", "aac": return "AAC"
        case "opus": return "Opus"
        case "vorbis": return "Vorbis"
        default: return String(codec.prefix(14)).uppercased()
        }
    }

    var macVideoScore: Int {
        switch Self.codecLabel(videoCodec) {
        case "H.264", "HEVC": 3
        case "AV1", "VP9": 2
        default: ext == "mp4" || ext == "mov" ? 2 : 1
        }
    }
}

struct QualityBuilder {
    let duration: Double?
    let hasFFmpeg: Bool

    func make(from formats: [MediaFormat]) throws -> [Quality] {
        let playable = formats.filter(\.playable)
        let videos = playable.filter(\.hasVideo)
        let sound = playable.filter { !$0.hasVideo && $0.hasAudio }
        let audio = preferredAudio(sound)
        let sourceHasSound = playable.contains(where: \.hasAudio)
        let available = videos.filter { $0.hasAudio || !sourceHasSound || (hasFFmpeg && audio != nil) }

        // One stop per actual resolution. Prefer smooth motion and native Mac
        // playback. Keep extractor order as the last tiebreaker (best last).
        let grouped = Dictionary(grouping: available) { $0.height ?? 0 }
        let heights = grouped.keys.sorted()
        var choices: [Quality] = []
        for height in heights where height > 0 || heights.count == 1 {
            guard let formats = grouped[height],
                  let best = formats.enumerated().max(by: {
                      videoRank($0.element, $0.offset) < videoRank($1.element, $1.offset)
                  })?.element else { continue }
            let companion = best.hasAudio ? nil : preferredAudio(sound, for: best)
            choices.append(videoQuality(best, with: companion))
        }
        if let audio {
            choices.append(audioQuality(audio, extract: false))
        } else if hasFFmpeg, let candidate = videos.filter(\.hasAudio).max(by: { audioSourceRank($0) < audioSourceRank($1) }) {
            choices.append(audioQuality(candidate, extract: true))
        }
        if choices.isEmpty && !videos.isEmpty && !hasFFmpeg { throw EngineError.missingFFmpeg }
        if choices.isEmpty && formats.contains(where: \.isProtected) { throw EngineError.protectedContent }
        return choices
    }

    private func videoRank(_ f: MediaFormat, _ position: Int) -> (Double, Double, Int, Int, Double, Int) {
        (f.languagePreference, f.fps ?? 0, f.macVideoScore, f.ext == "mp4" ? 1 : 0, f.bandwidth ?? 0, position)
    }

    // If the audio is embedded, preserve the best available sound. At equal
    // quality, prefer copying AAC and downloading the smallest video track.
    private func audioSourceRank(_ f: MediaFormat) -> (Double, Double, Int, Int64, Int) {
        (f.languagePreference, f.audioRate ?? 0, MediaFormat.codecLabel(f.audioCodec) == "AAC" ? 1 : 0,
         -(f.bytes(duration: duration) ?? Int64.max), -(f.height ?? Int.max))
    }

    private func preferredAudio(_ formats: [MediaFormat], for video: MediaFormat? = nil) -> MediaFormat? {
        func rank(_ f: MediaFormat, _ position: Int) -> (Double, Int, Double, Int) {
            let match = video?.ext == "webm"
                ? ["webm", "opus", "ogg"].contains(f.ext)
                : ["m4a", "aac", "mp4"].contains(f.ext)
            return (f.languagePreference, match ? 1 : 0, f.bandwidth ?? 0, position)
        }
        return formats.enumerated().max { rank($0.element, $0.offset) < rank($1.element, $1.offset) }?.element
    }

    private func videoQuality(_ video: MediaFormat, with audio: MediaFormat?) -> Quality {
        let tracks = [video, audio].compactMap { $0 }
        let sizes = tracks.map { $0.bytes(duration: duration) }
        let bytes = sizes.contains(nil) ? nil : sizes.compactMap { $0 }.reduce(0, +)
        let container: String
        if let audio {
            if ["mp4", "mov", "m4v"].contains(video.ext) && ["aac", "m4a", "mp4"].contains(audio.ext) {
                container = "mp4"
            } else if video.ext == "webm" && ["webm", "opus", "ogg"].contains(audio.ext) {
                container = "webm"
            } else {
                container = "mkv"
            }
        } else {
            container = video.ext
        }
        let ids = tracks.map(\.id)
        var choice = Quality(
            id: "video/" + ids.joined(separator: "+"), kind: .video,
            label: video.height.map { "\($0)p" } ?? "Original",
            height: video.height, fps: video.fps, fileExtension: container,
            codec: MediaFormat.codecLabel(video.videoCodec), bytes: bytes,
            estimated: bytes != nil && (audio != nil || video.size == nil)
        )
        choice.plan = FormatPlan(trackIDs: ids, sizes: sizes, extractAudio: false)
        return choice
    }

    private func audioQuality(_ audio: MediaFormat, extract: Bool) -> Quality {
        let sourceBytes = audio.bytes(duration: duration)
        // Bitrate is not known for a newly encoded track. Only estimate when
        // AAC can be copied directly from the source container.
        let codec = MediaFormat.codecLabel(audio.audioCodec)
        let bytes = extract
            ? MediaFormat.estimate(kbps: codec == "AAC" ? audio.audioRate : nil, duration: duration)
            : sourceBytes
        var choice = Quality(
            id: "audio/" + audio.id, kind: .audio, label: "Audio", height: nil, fps: nil,
            fileExtension: extract ? "m4a" : audio.ext, codec: extract ? "AAC" : codec, bytes: bytes,
            estimated: bytes != nil && (extract || audio.size == nil),
            audioBitrate: extract && codec != "AAC" ? nil : (audio.audioRate ?? (extract ? nil : audio.bandwidth))
        )
        choice.plan = FormatPlan(trackIDs: [audio.id], sizes: [sourceBytes], extractAudio: extract)
        return choice
    }
}
