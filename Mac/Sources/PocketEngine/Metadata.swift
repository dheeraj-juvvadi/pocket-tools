import Foundation

/// Decode only the fields the picker needs. A full yt-dlp document can also
/// include cookies, headers and thousands of temporary fragment URLs.
struct MetadataDocument: Decodable {
    private struct Thumbnail: Decodable { let url: String? }

    private let entries: [MetadataDocument?]?
    private let count: Int?
    private let index: Int?
    private let name: String?
    private let source: String?
    private let id: String?
    private let thumbnail: URL?
    private let duration: Double?
    private let formats: [MediaFormat]
    private let isLive: Bool
    private let isProtected: Bool
    private let unavailable: Bool

    private enum Field: String, CodingKey {
        case entries, playlist_count, playlist_index, id, title, uploader, channel, thumbnail, thumbnails
        case duration, formats, is_live, live_status, _has_drm, availability
    }

    init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: Field.self)
        entries = try box.decodeIfPresent([MetadataDocument?].self, forKey: .entries)
        count = box.number(.playlist_count).map(Int.init)
        index = box.number(.playlist_index).map(Int.init)
        name = box.text(.title).map(Self.displayText)
        source = (box.text(.uploader) ?? box.text(.channel)).map(Self.displayText)
        id = box.text(.id).map { String($0.prefix(512)) }
        let poster = box.text(.thumbnail).flatMap { try? Downloader.validatedURL($0) }
        let thumbnails = try? box.decode([Thumbnail].self, forKey: .thumbnails)
        thumbnail = poster ?? thumbnails?.reversed().lazy.compactMap { photo -> URL? in
            guard let link = photo.url else { return nil }
            return try? Downloader.validatedURL(link)
        }.first
        duration = box.number(.duration).flatMap { $0 < 31_536_000 ? $0 : nil }
        formats = try box.decodeIfPresent([MediaFormat].self, forKey: .formats) ?? []
        isLive = box.flag(.is_live) || ["is_live", "is_upcoming"].contains(box.text(.live_status))
        isProtected = box.flag(._has_drm)
        unavailable = ["premium_only", "subscriber_only", "needs_auth", "private"].contains(box.text(.availability))
    }

    static func parse(_ data: Data, page: URL, selected: MediaItem? = nil, hasFFmpeg: Bool) throws -> MediaCollection {
        guard let document = try? JSONDecoder().decode(Self.self, from: data) else { throw EngineError.metadata }
        let title = document.name ?? page.host ?? "Video"
        let rows = document.entries ?? [document]
        let limit = Downloader.itemLimit
        var result: [MediaItem] = []
        var skipped: EngineError?
        for (offset, candidate) in rows.prefix(limit).enumerated() {
            guard let row = candidate else { continue }
            let listingIndex = document.entries == nil ? nil : offset + 1
            let index = row.index ?? selected?.playlistIndex ?? listingIndex
            if let expected = selected?.playlistIndex, expected != index { continue }
            if let id = selected?.sourceID, let received = row.id, id != received {
                throw EngineError.sourceChanged
            }
            do {
                let item = try row.item(
                    page: page, index: index, original: selected, hasFFmpeg: hasFFmpeg,
                    allowUnresolved: document.entries != nil && selected == nil
                )
                result.append(item)
            } catch let error as EngineError {
                skipped = skipped ?? error
            }
        }
        guard !result.isEmpty else { throw skipped ?? (selected == nil ? EngineError.noMedia : .sourceChanged) }
        let hasMore = selected == nil && max(rows.count, document.count ?? 0) > limit
        return MediaCollection(title: title, items: result, hasMore: hasMore)
    }

    private func item(page: URL, index: Int?, original: MediaItem?, hasFFmpeg: Bool, allowUnresolved: Bool) throws -> MediaItem {
        if isLive { throw EngineError.liveStream }
        if isProtected { throw EngineError.protectedContent }
        if unavailable { throw EngineError.privateContent }
        let duration = duration ?? original?.duration
        let choices = try QualityBuilder(duration: duration, hasFFmpeg: hasFFmpeg).make(from: formats)
        guard !choices.isEmpty || (allowUnresolved && formats.isEmpty) else { throw EngineError.noMedia }
        let host = page.host ?? "Video"
        let source = source ?? original?.source ?? (host.hasPrefix("www.") ? String(host.dropFirst(4)) : host)
        var result = MediaItem(
            id: original?.id ?? "\(index ?? 0):\(id ?? host)", title: name ?? original?.title ?? index.map { "Video \($0)" } ?? host,
            source: source, url: page, thumbnail: thumbnail ?? original?.thumbnail, duration: duration,
            playlistIndex: index, qualities: choices
        )
        result.sourceID = id
        if thumbnail == nil, let direct = formats.first(where: { $0.isDirect && $0.playable && $0.hasVideo }) {
            result.previewMediaURL = direct.url
        }
        if formats.count == 1, let only = formats.first, only.isDirect, only.playable,
           only.height == nil || duration == nil || only.size == nil {
            result.probeURL = only.url
        }
        return result
    }

    private static func displayText(_ raw: String) -> String {
        raw.prefix(512).split(whereSeparator: { $0.isWhitespace || $0.isNewline }).joined(separator: " ")
    }
}

/// A direct MP4 can arrive without dimensions, duration or a byte count.
/// Enrich only the selected item, with strict probe time and input limits.
struct ProbeDocument: Decodable {
    struct Stream: Decodable {
        let codec_type: String?
        let codec_name: String?
        let width: Int?
        let height: Int?
        let avg_frame_rate: String?
        let bit_rate: String?

        var fps: Double? {
            guard let values = avg_frame_rate?.split(separator: "/"), values.count == 2,
                  let numerator = Double(values[0]), let denominator = Double(values[1]),
                  denominator > 0, numerator > 0, numerator / denominator <= 1_000 else { return nil }
            return numerator / denominator
        }
    }
    struct Container: Decodable {
        let size: String?
        let duration: String?
    }
    let streams: [Stream]
    let format: Container?

    func updating(_ item: MediaItem) -> MediaItem {
        guard let first = item.qualities.first, var plan = first.plan, plan.trackIDs.count == 1 else { return item }
        let video = streams.first { $0.codec_type == "video" }
        let audio = streams.first { $0.codec_type == "audio" }
        guard video != nil || audio != nil else { return item }
        let duration = format?.duration.flatMap(Double.init).flatMap { (0..<31_536_000).contains($0) && $0 > 0 ? $0 : nil } ?? item.duration
        let exactSize = format?.size.flatMap(Int64.init).flatMap { (1..<100_000_000_000_000_000).contains($0) ? $0 : nil }
        let size = exactSize ?? first.bytes
        plan = FormatPlan(trackIDs: plan.trackIDs, sizes: [size], extractAudio: false)
        var choices: [Quality] = []
        if let video, first.kind == .video {
            let height = video.height.map { min($0, video.width ?? $0) }.flatMap { (1...65_535).contains($0) ? $0 : nil } ?? first.height
            var choice = Quality(
                id: first.id, kind: .video, label: height.map { "\($0)p" } ?? first.label,
                height: height, fps: video.fps ?? first.fps, fileExtension: first.fileExtension,
                codec: MediaFormat.codecLabel(video.codec_name) ?? first.codec,
                bytes: size, estimated: exactSize == nil && first.estimated
            )
            choice.plan = plan
            choices.append(choice)
        }
        if let audio, let audioChoice = item.qualities.first(where: { $0.kind == .audio }) {
            let extract = audioChoice.plan?.extractAudio == true
            let codec = MediaFormat.codecLabel(audio.codec_name)
            let bitrate = audio.bit_rate.flatMap(Double.init).map { $0 / 1_000 }
            let bytes = extract ? MediaFormat.estimate(kbps: codec == "AAC" ? bitrate : nil, duration: duration) : size
            var choice = Quality(
                id: audioChoice.id, kind: .audio, label: "Audio", height: nil, fps: nil,
                fileExtension: audioChoice.fileExtension, codec: extract ? "AAC" : codec,
                bytes: bytes, estimated: extract ? bytes != nil : exactSize == nil && first.estimated,
                audioBitrate: extract && codec != "AAC" ? nil : bitrate
            )
            choice.plan = FormatPlan(trackIDs: plan.trackIDs, sizes: [size], extractAudio: extract)
            choices.append(choice)
        }
        guard !choices.isEmpty else { return item }
        var enriched = MediaItem(
            id: item.id, title: item.title, source: item.source, url: item.url, thumbnail: item.thumbnail,
            duration: duration, playlistIndex: item.playlistIndex, qualities: choices
        )
        enriched.sourceID = item.sourceID
        enriched.previewMediaURL = video == nil ? nil : item.previewMediaURL
        return enriched
    }
}
