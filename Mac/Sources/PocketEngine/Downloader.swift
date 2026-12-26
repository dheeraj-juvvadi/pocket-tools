import Foundation

public struct Downloader: Sendable {
    static let itemLimit = 100
    private let directories: [URL]

    public init() {
        self.init(directories: ["/opt/homebrew/bin", "/usr/local/bin"].map { URL(fileURLWithPath: $0, isDirectory: true) })
    }

    init(directories: [URL]) { self.directories = directories }

    public var hasYTDLP: Bool { tool("yt-dlp") != nil }
    public var hasFFmpeg: Bool { ffmpegDirectory != nil }

    private var ffmpegDirectory: URL? {
        directories.first { folder in
            ["ffmpeg", "ffprobe"].allSatisfy {
                FileManager.default.isExecutableFile(atPath: folder.appendingPathComponent($0).path)
            }
        }
    }

    private func tool(_ name: String) -> URL? {
        directories.lazy.map { $0.appendingPathComponent(name) }.first {
            FileManager.default.isExecutableFile(atPath: $0.path)
        }
    }

    public static func validatedURL(_ pasted: String) throws -> URL {
        let text = pasted.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.utf8.count <= 65_536,
              text.rangeOfCharacter(from: .whitespacesAndNewlines.union(.controlCharacters)) == nil,
              !text.contains("\\"),
              let url = URL(string: text), let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https", let host = url.host, !host.isEmpty,
              !host.contains(".."), host != ".",
              url.user == nil, url.password == nil, url.port.map({ (1...65_535).contains($0) }) ?? true else {
            throw EngineError.invalidURL
        }
        // Foundation accepts escaped host separators and drops overflowing port
        // numbers. Reject ambiguous authorities before invoking another parser.
        let authority = text.dropFirst(scheme.count + 3).prefix { !"/?#".contains($0) }
        guard !authority.contains("%"), !authority.hasSuffix(":"),
              !authority.contains(":") || authority.hasSuffix("]") || url.port != nil else {
            throw EngineError.invalidURL
        }
        return url
    }

    public func inspect(_ pasted: String) async throws -> MediaCollection {
        try Task.checkCancellation()
        return try await metadata(page: Self.validatedURL(pasted), selected: nil)
    }

    public func resolve(_ item: MediaItem) async throws -> MediaItem {
        try Task.checkCancellation()
        let page = try Self.validatedURL(item.url.absoluteString)
        var result = item
        if item.qualities.isEmpty {
            let collection = try await metadata(page: page, selected: item)
            guard collection.items.count == 1, let selected = collection.items.first else { throw EngineError.sourceChanged }
            result = selected
        }
        if let url = result.probeURL, let executable = tool("ffprobe") {
            let command = Command(executable: executable, arguments: [
                "-v", "error", "-rw_timeout", "3500000", "-protocol_whitelist", "http,https,tcp,tls",
                "-analyzeduration", "1000000", "-probesize", "1048576",
                "-show_entries", "format=duration,size:stream=codec_type,width,height,avg_frame_rate,codec_name,bit_rate",
                "-of", "json", url.absoluteString
            ], timeout: 5, limit: 256 * 1_024)
            if let data = try? await command.run(), let probe = try? JSONDecoder().decode(ProbeDocument.self, from: data) {
                result = probe.updating(result)
            }
            try Task.checkCancellation()
            result.probeURL = nil
        }
        return result
    }

    public func download(_ item: MediaItem, quality: Quality, to folder: URL,
                         progress: @escaping @MainActor @Sendable (TransferProgress) -> Void = { _ in }) async throws -> URL {
        try Task.checkCancellation()
        let page = try Self.validatedURL(item.url.absoluteString)
        guard let executable = tool("yt-dlp") else { throw EngineError.missingYTDLP }
        guard let plan = quality.plan, item.qualities.contains(quality) else { throw EngineError.sourceChanged }
        guard !plan.requiresFFmpeg || hasFFmpeg else { throw EngineError.missingFFmpeg }
        let output = try Output(folder: folder)
        defer { output.removeStaging() }

        let (lines, sink) = AsyncStream<String>.makeStream(bufferingPolicy: .bufferingNewest(64))
        let command = Command(executable: executable,
                              arguments: downloadArguments(page: page, index: item.playlistIndex, quality: quality, plan: plan),
                              directory: output.staging, limit: 131_072, fallback: .transfer, lines: sink)
        async let result = command.run()
        var tracker = ProgressTracker(plan)
        for await line in lines {
            try Task.checkCancellation()
            if let update = tracker.consume(line) { await progress(update) }
        }
        let data = try await result
        if let update = tracker.finish() { await progress(update) }
        try Task.checkCancellation()
        return try output.save(data, item: item, kind: quality.kind)
    }

    /// When an explicitly selected direct video has no poster, decode a single
    /// small frame in memory. Browsing a playlist never starts this process.
    package func previewImage(for item: MediaItem) async throws -> Data {
        guard let raw = item.previewMediaURL, item.thumbnail == nil,
              let executable = tool("ffmpeg") else { throw EngineError.noMedia }
        let url = try Self.validatedURL(raw.absoluteString)
        var arguments = [
            "-nostdin", "-loglevel", "error", "-rw_timeout", "3500000", "-protocol_whitelist", "http,https,tcp,tls",
            "-analyzeduration", "1000000", "-probesize", "1048576", "-threads", "2", "-filter_threads", "1",
            "-i", url.absoluteString
        ]
        if let duration = item.duration, duration > 1 { arguments += ["-ss", "0.25"] }
        arguments += [
            "-an", "-sn", "-dn", "-frames:v", "1", "-vf", "scale=832:576:force_original_aspect_ratio=decrease",
            "-vcodec", "mjpeg", "-q:v", "3", "-f", "image2pipe", "pipe:1"
        ]
        return try await Command(executable: executable, arguments: arguments, timeout: 6, limit: 2 * 1_024 * 1_024).run()
    }

    private var baseArguments: [String] {
        var args = [
            "--ignore-config", "--no-plugin-dirs", "--no-remote-components", "--no-update", "--no-cache-dir",
            "--no-warnings", "--color", "never", "--socket-timeout", "15", "--extractor-retries", "1",
            "--retries", "2", "--fragment-retries", "2", "--abort-on-unavailable-fragments",
            "--concat-playlist", "never"
        ]
        if let ffmpegDirectory { args += ["--ffmpeg-location", ffmpegDirectory.path] }
        return args
    }

    private func metadata(page: URL, selected: MediaItem?) async throws -> MediaCollection {
        guard let executable = tool("yt-dlp") else { throw EngineError.missingYTDLP }
        var args = baseArguments + ["--simulate", "--dump-single-json"]
        if let selected {
            args += ["--no-flat-playlist"] + Self.selection(selected.playlistIndex)
        } else {
            args += ["--flat-playlist", "--yes-playlist", "--playlist-items", "1:\(Self.itemLimit + 1)"]
        }
        let command = Command(executable: executable, arguments: args + ["--", page.absoluteString], timeout: 50)
        let data = try await command.run()
        try Task.checkCancellation()
        let result = try MetadataDocument.parse(data, page: page, selected: selected, hasFFmpeg: hasFFmpeg)
        try Task.checkCancellation()
        return result
    }

    private static func selection(_ index: Int?) -> [String] {
        [index == nil ? "--no-playlist" : "--yes-playlist", "--playlist-items", String(index ?? 1)]
    }

    private func downloadArguments(page: URL, index: Int?, quality: Quality, plan: FormatPlan) -> [String] {
        let selector = plan.trackIDs.map { "b*[format_id=\"\($0)\"]" }.joined(separator: "+")
        var args = baseArguments + Self.selection(index) + [
            "--no-flat-playlist", "--no-simulate", "--no-overwrites", "--no-post-overwrites", "--no-mtime",
            "--match-filters", "!is_live", "--format", selector, "--output", "media.%(ext)s",
            "--newline", "--progress", "--progress-delta", "0.15",
            "--progress-template", "download:P|%(progress.status)s|%(info.format_id)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s",
            "--progress-template", "postprocess:X|%(progress.status)s|%(progress.postprocessor)s",
            "--print", "before_dl:I|%(id)j", "--print", "after_move:S|%(filepath)j"
        ]
        if plan.extractAudio {
            args += ["--extract-audio", "--audio-format", "m4a", "--audio-quality", "192K"]
        } else if plan.trackIDs.count > 1 {
            args += ["--merge-output-format", quality.fileExtension]
        }
        return args + ["--", page.absoluteString]
    }
}
