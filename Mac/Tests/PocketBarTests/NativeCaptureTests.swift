import AppKit
import Foundation
import PocketEngine
import SwiftUI
import Testing
@testable import PocketBar

/// Opt-in, local-only rendering of the same NSHostingView used by the popover.
/// No window is ordered onscreen, and no account or live URL is read.
@MainActor
struct NativeCaptureTests {
    @Test(.enabled(if: ProcessInfo.processInfo.environment["POCKET_CAPTURE_DIR"] != nil))
    func renderPanels() async throws {
        _ = NSApplication.shared
        let root = try #require(ProcessInfo.processInfo.environment["POCKET_CAPTURE_DIR"])
        let folder = URL(fileURLWithPath: root, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let domain = "dev.pocket.capture." + UUID().uuidString
        let prefs = try #require(UserDefaults(suiteName: domain))
        defer { prefs.removePersistentDomain(forName: domain) }
        let panel = PanelModel(engine: CaptureEngine(), defaults: prefs)
        panel.lastBrowser = Browser.supported.first
        panel.browsers = Array(Browser.supported.prefix(3))
        func localPoster(_ key: String) throws -> URL? {
            guard let path = ProcessInfo.processInfo.environment[key] else { return nil }
            let image = try #require(NSImage(contentsOfFile: path))
            let cg = try #require(image.cgImage(forProposedRect: nil, context: nil, hints: nil))
            let url = try Downloader.validatedURL("https://media.example/\(key).jpg")
            ArtworkCache.shared.insert(cg, for: url)
            return url
        }
        let videos = zip([360, 480, 720, 1080, 1440, 2160], [9_200_000, 13_700_000, 23_400_000, 49_100_000, 86_700_000, 178_000_000]).map {
            Quality(id: "v-\($0)", kind: .video, label: "\($0)p", height: $0, fps: 24, fileExtension: "mp4",
                    codec: $0 > 1080 ? "HEVC" : "H.264", bytes: Int64($1), estimated: false)
        }
        let audio = Quality(id: "aac", kind: .audio, label: "Audio", height: nil, fps: nil, fileExtension: "m4a",
                            codec: "AAC", bytes: 3_808_000, estimated: true, audioBitrate: 224)
        let page = try Downloader.validatedURL("https://media.example/collection")
        let first = MediaItem(id: "1", title: "Night Run", source: "Vantage S", url: page,
                              thumbnail: try localPoster("POCKET_CAPTURE_IMAGE"), duration: 136, playlistIndex: 1, qualities: videos + [audio])
        let second = MediaItem(id: "2", title: "Behind the wheel", source: "Vantage S", url: page,
                               thumbnail: try localPoster("POCKET_CAPTURE_SECOND"), duration: 48, playlistIndex: 2, qualities: [])
        for appearance in [PocketAppearance.dark, .light] {
            panel.appearance = appearance
            panel.home(resetInput: true)
            let prefix = appearance.rawValue.lowercased() + "-"
            func save(_ name: String) async throws {
                try await capture(PocketPanel(model: panel), destination: folder.appendingPathComponent(prefix + name + ".png"))
            }
            try await save("home")
            panel.collection = MediaCollection(title: "On the road", items: [first, second], hasMore: false)
            panel.page = .collection
            try await save("collection")
            panel.selectingBatch = true
            panel.batchIDs = [first.id, second.id]
            try await save("batch")
            panel.selectingBatch = false
            panel.batchIDs.removeAll()
            panel.current = first
            panel.chosen = videos[3]
            panel.page = .quality
            try await save("quality")
            panel.chosen = audio
            try await save("audio")
            panel.go(to: .preferences)
            try await save("settings")
            panel.go(to: .transfers)
            try await save("downloads")
            panel.queue.enqueue([first, second], request: .video(maxHeight: 1080), to: panel.folder)
            try await Task.sleep(for: .milliseconds(35))
            try await save("queue")
            await panel.queue.cancelAll()
            if appearance == .dark {
                panel.home(resetInput: true)
                let original = Quality(id: "original", kind: .video, label: "Original", height: nil,
                                       fps: nil, fileExtension: "mov", codec: nil, bytes: nil, estimated: false)
                panel.current = MediaItem(id: "3", title: "Racing through the narrow streets of the city after midnight",
                                          source: "Field recording", url: page, thumbnail: nil, duration: 752,
                                          playlistIndex: nil, qualities: [original])
                panel.chosen = original
                panel.page = .quality
                try await save("original")
                panel.home()
                panel.lastBrowser = nil
                panel.browsers = []
                panel.input = "https://media.example/clip"
                panel.error = EngineError.unsupported.localizedDescription
                try await save("error")
                panel.lastBrowser = Browser.supported.first
                panel.browsers = Array(Browser.supported.prefix(3))
            }
        }
    }

    @Test(.enabled(if: ProcessInfo.processInfo.environment["POCKET_CAPTURE_DIR"] != nil))
    func renderSavedMovies() async throws {
        _ = NSApplication.shared
        let root = try #require(ProcessInfo.processInfo.environment["POCKET_CAPTURE_DIR"])
        let folder = URL(fileURLWithPath: root, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let domain = "dev.pocket.capture." + UUID().uuidString
        let prefs = try #require(UserDefaults(suiteName: domain))
        defer { prefs.removePersistentDomain(forName: domain) }
        let examples = ["In the studio.mp4", "Pocket walkthrough.mov", "Field notes.m4a"].enumerated().map { i, name in
            SavedFile(id: UUID(), url: folder.appendingPathComponent(name),
                      title: (name as NSString).deletingPathExtension, quality: ["720p", "1080p", "Audio"][i],
                      savedAt: .now.addingTimeInterval(-Double((i+1)*300)))
        }
        prefs.set(try JSONEncoder().encode(examples), forKey: "pocket.history")
        let panel = PanelModel(engine: CaptureEngine(), defaults: prefs)
        panel.go(to: .transfers)
        for appearance in [PocketAppearance.dark, .light] {
            panel.appearance = appearance
            let path = folder.appendingPathComponent(appearance.rawValue.lowercased() + "-saved.png")
            try await capture(PocketPanel(model: panel), destination: path)
        }
    }

    private func capture(_ root: some View, destination: URL) async throws {
        let view = NSHostingView(rootView: root)
        let window = NSWindow(contentRect: .init(x: 0, y: 0, width: 396, height: 540),
                              styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.contentView = view
        defer { window.contentView = nil; window.close() }
        let size = view.fittingSize
        window.setContentSize(size)
        view.layoutSubtreeIfNeeded()
        try await Task.sleep(for: .milliseconds(100))
        view.layoutSubtreeIfNeeded()
        let bitmap = try #require(NSBitmapImageRep(bitmapDataPlanes: nil,
            pixelsWide: Int(size.width * 2), pixelsHigh: Int(size.height * 2),
            bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
            colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0))
        bitmap.size = size
        view.cacheDisplay(in: view.bounds, to: bitmap)
        let data = try #require(bitmap.representation(using: .png, properties: [:]))
        try data.write(to: destination)
    }
}

private struct CaptureEngine: MediaEngine {
    let hasYTDLP = true
    let hasFFmpeg = true
    func inspect(_ pasted: String) async throws -> MediaCollection { throw EngineError.noMedia }
    func resolve(_ item: MediaItem) async throws -> MediaItem { item }
    func download(_ item: MediaItem, quality: Quality, to folder: URL,
                  progress: @escaping @MainActor @Sendable (TransferProgress) -> Void) async throws -> URL {
        let size = try #require(quality.bytes)
        let done = Int64(Double(size) * 0.54)
        await progress(.init(stage: .downloading, fraction: Double(done) / Double(size), downloadedBytes: done,
                             totalBytes: size, bytesPerSecond: 3_200_000, eta: Double(size - done) / 3_200_000))
        try await Task.sleep(for: .seconds(20))
        throw CancellationError()
    }
}
