import Foundation
import Network
import Testing
@testable import PocketEngine

/// Synthetic streams and a loopback-only server keep integration tests independent
/// of live services. No cookies, account, downloaded media or fixtures on disk.
struct LocalMediaTests {
    @Test(.enabled(if: Downloader().hasYTDLP && Downloader().hasFFmpeg), .timeLimit(.minutes(1)))
    @MainActor
    func selectDownloadMergeAndExtract() async throws {
        let engine = Downloader()
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let files = try await mediaFiles(in: folder.url)
        let server = try await LoopbackServer(files: files)
        defer { server.listener.cancel() }

        let list = try await engine.inspect(server.url("index.html"))
        #expect(list.title == "Sight and Sound")
        #expect(list.items.count == 2)
        #expect(list.items.map(\.playlistIndex) == [1, 2])
        let selected = try await engine.resolve(try #require(list.items.last))
        #expect(selected.duration.map { abs($0 - 2.5) < 0.05 } == true)
        #expect(selected.thumbnail?.lastPathComponent == "second.jpg")
        let video = try #require(selected.qualities.first(where: { $0.kind == .video }))
        #expect(video.label == "180p")
        #expect(video.codec == "H.264")
        #expect(video.fps == 8)
        #expect(video.bytes == files["second.mp4"].map { Int64($0.count) })
        #expect(!video.estimated)

        var events: [TransferProgress] = []
        let saved = try await engine.download(selected, quality: video, to: folder.url) { events.append($0) }
        #expect(try Data(contentsOf: saved) == files["second.mp4"])
        #expect(try Data(contentsOf: saved) != files["first.mp4"])
        #expect(events.contains { $0.stage == .downloading })
        #expect(events.last?.stage == .processing)
        #expect(saved.lastPathComponent == "Sight and Sound (2).mp4")

        // A second save preserves the first and publishes a new file.
        let repeatSave = try await engine.download(selected, quality: video, to: folder.url)
        #expect(repeatSave != saved)
        #expect(try Data(contentsOf: saved) == Data(contentsOf: repeatSave))

        let audio = try #require(selected.qualities.first(where: { $0.kind == .audio }))
        #expect(audio.fileExtension == "m4a")
        let track = try await engine.download(selected, quality: audio, to: folder.url)
        #expect(track.pathExtension == "m4a")
        #expect(try await streamTypes(in: track) == ["audio"])

        let direct = try await engine.inspect(server.url("first.mp4"))
        let silent = try await engine.resolve(try #require(direct.items.first))
        #expect(silent.qualities.count == 1)
        #expect(silent.qualities.first?.kind == .video)
        #expect(silent.qualities.first?.height == 180)
        let still = try await engine.previewImage(for: silent)
        #expect(still.starts(with: [0xff, 0xd8]))

        let manifest = try await engine.inspect(server.url("clips.mpd"))
        let split = try #require(manifest.items.first)
        let option = try #require(split.qualities.first(where: { $0.kind == .video }))
        #expect(option.plan?.trackIDs.count == 2)
        var splitProgress: [TransferProgress] = []
        let merged = try await engine.download(split, quality: option, to: folder.url) { splitProgress.append($0) }
        #expect(try await streamTypes(in: merged) == ["audio", "video"])
        #expect(merged.pathExtension == "mp4")
        let fractions = splitProgress.compactMap(\.fraction)
        #expect(fractions == fractions.sorted())
        #expect(splitProgress.last?.stage == .processing)

        // Select the lower rendition deliberately. A "best" fallback would
        // still produce a playable file but violate the user's quality choice.
        let stream = try await engine.inspect(server.url("master.m3u8"))
        let adaptive = try #require(stream.items.first)
        let variants = adaptive.qualities.filter { $0.kind == .video }
        #expect(variants.compactMap(\.height) == [90, 180])
        let low = try #require(variants.first)
        let small = try await engine.download(adaptive, quality: low, to: folder.url)
        let probe = try #require(binary("ffprobe"))
        let dimensions = try await Command(executable: probe, arguments: [
            "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=height", "-of", "csv=p=0", small.path
        ], timeout: 5).run()
        #expect(String(decoding: dimensions, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines) == "90")
        #expect(try await streamTypes(in: small) == ["audio", "video"])
        #expect(try FileManager.default.contentsOfDirectory(atPath: folder.url.path).allSatisfy { !$0.hasPrefix(".pocket-") })
    }

    private func mediaFiles(in directory: URL) async throws -> [String: Data] {
        let ffmpeg = try #require(binary("ffmpeg"))
        let commands = [
            ["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=8", "-f", "lavfi", "-i", "sine=frequency=310:sample_rate=24000",
             "-t", "2.5", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
             "-movflags", "+faststart", "second.mp4"],
            ["-i", "second.mp4", "-map", "0:v", "-c", "copy", "-movflags", "+faststart", "first.mp4"],
            ["-i", "second.mp4", "-map", "0:v", "-map", "0:a", "-c", "copy", "-f", "dash", "-seg_duration", "0.5",
             "-adaptation_sets", "id=0,streams=v id=1,streams=a", "clips.mpd"],
            ["-i", "second.mp4", "-c", "copy", "-f", "hls", "-hls_playlist_type", "vod", "high.m3u8"],
            ["-i", "second.mp4", "-vf", "scale=160:90", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "copy",
             "-f", "hls", "-hls_playlist_type", "vod", "low.m3u8"]
        ]
        for args in commands {
            _ = try await Command(executable: ffmpeg, arguments: ["-nostdin", "-loglevel", "error"] + args,
                                  directory: directory, timeout: 12).run()
        }
        var files: [String: Data] = [:]
        for url in try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) {
            files[url.lastPathComponent] = try Data(contentsOf: url)
        }
        files["index.html"] = Data("""
            <!DOCTYPE html><title>Sight and Sound</title>
            <video src="first.mp4" poster="first.jpg"></video>
            <video src="second.mp4" poster="second.jpg"></video>
            """.utf8)
        files["master.m3u8"] = Data("""
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=415000,RESOLUTION=320x180,CODECS="avc1.42C00B,mp4a.40.2"
            high.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=175000,RESOLUTION=160x90,CODECS="avc1.42C00A,mp4a.40.2"
            low.m3u8

            """.utf8)
        return files
    }

    private func streamTypes(in url: URL) async throws -> [String] {
        let probe = try #require(binary("ffprobe"))
        let command = Command(executable: probe, arguments: [
            "-v", "error", "-show_entries", "stream=codec_type", "-of", "csv=p=0", url.path
        ], timeout: 5)
        return String(decoding: try await command.run(), as: UTF8.self).split(whereSeparator: \.isNewline).map(String.init).sorted()
    }

    private func binary(_ name: String) -> URL? {
        ["/opt/homebrew/bin", "/usr/local/bin"].map { URL(fileURLWithPath: $0 + "/" + name) }
            .first { FileManager.default.isExecutableFile(atPath: $0.path) }
    }
}

final class TestFolder: Sendable {
    let url: URL

    init() throws {
        url = FileManager.default.temporaryDirectory.appendingPathComponent("Pocket 100% " + UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: false)
    }

    deinit { try? FileManager.default.removeItem(at: url) }
}

private struct LoopbackServer {
    let listener: NWListener
    let port: NWEndpoint.Port

    init(files: [String: Data]) async throws {
        let queue = DispatchQueue(label: "PocketEngineTests.loopback")
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        let server = try NWListener(using: parameters)
        server.newConnectionHandler = { connection in
            connection.start(queue: queue)
            connection.receive(minimumIncompleteLength: 1, maximumLength: 16_384) { bytes, _, _, _ in
                guard let bytes, let line = String(decoding: bytes, as: UTF8.self).split(whereSeparator: \.isNewline).first
                else { connection.cancel(); return }
                let parts = line.split(separator: " ")
                guard parts.count >= 2 else { connection.cancel(); return }
                let path = String(parts[1].dropFirst())
                let body = files[path] ?? Data()
                let status = files[path] == nil ? "404 Not Found" : "200 OK"
                let type: String
                if path.hasSuffix(".html") { type = "text/html" }
                else if path.hasSuffix(".mpd") { type = "application/dash+xml" }
                else if path.hasSuffix(".m3u8") { type = "application/vnd.apple.mpegurl" }
                else if path.hasSuffix(".ts") { type = "video/mp2t" }
                else { type = "video/mp4" }
                var response = Data("HTTP/1.1 \(status)\r\nContent-Type: \(type)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n".utf8)
                if parts.first == "GET" { response.append(body) }
                connection.send(content: response, completion: .contentProcessed { _ in connection.cancel() })
            }
        }
        port = try await withCheckedThrowingContinuation { continuation in
            server.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    server.stateUpdateHandler = nil
                    if let port = server.port { continuation.resume(returning: port) }
                    else { continuation.resume(throwing: EngineError.network) }
                case .failed(let error):
                    server.stateUpdateHandler = nil
                    continuation.resume(throwing: error)
                default: break
                }
            }
            server.start(queue: queue)
        }
        listener = server
    }

    func url(_ name: String) -> String { "http://127.0.0.1:\(port.rawValue)/\(name)" }
}
