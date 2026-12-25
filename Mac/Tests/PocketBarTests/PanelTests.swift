import Foundation
import PocketEngine
import Testing
@testable import PocketBar

struct TestEngine: MediaEngine {
    let hasYTDLP = true
    let hasFFmpeg = true
    var fail = false
    var delay = Duration.milliseconds(15)

    static func clip(_ id: String = "1", qualities: [Quality]? = nil) -> MediaItem {
        MediaItem(id: id, title: "Frame \(id)", source: "media.example", url: URL(string: "https://media.example/clip?sig=private")!,
                  thumbnail: nil, duration: 62, playlistIndex: Int(id), qualities: qualities ?? formats)
    }

    static let formats: [Quality] = [360, 720, 1080, 2160].map { height in
        Quality(id: String(height), kind: .video, label: "\(height)p", height: height, fps: 30,
                fileExtension: "mp4", codec: "H.264", bytes: Int64(height * 42_000), estimated: true)
    } + [Quality(id: "a", kind: .audio, label: "Audio", height: nil, fps: nil, fileExtension: "m4a",
                 codec: "AAC", bytes: 720_000, estimated: false)]

    func inspect(_ pasted: String) async throws -> MediaCollection {
        try await Task.sleep(for: delay)
        if fail { throw EngineError.network }
        return .init(title: "Clips", items: [Self.clip(), Self.clip("2")], hasMore: false)
    }
    func resolve(_ item: MediaItem) async throws -> MediaItem {
        try await Task.sleep(for: delay)
        return item.qualities.isEmpty ? Self.clip(item.id) : item
    }
    func download(_ item: MediaItem, quality: Quality, to folder: URL,
                  progress: @escaping @MainActor @Sendable (TransferProgress) -> Void) async throws -> URL {
        try await Task.sleep(for: delay)
        if fail { throw EngineError.network }
        await progress(.init(stage: .downloading, fraction: 1, downloadedBytes: nil, totalBytes: nil, bytesPerSecond: nil, eta: nil))
        return folder.appendingPathComponent(item.title + "." + quality.fileExtension)
    }
}

@MainActor
struct PanelTests {
    private func makePanel(fail: Bool = false) -> PanelModel {
        let suite = "dev.pocket.panel.tests." + UUID().uuidString
        return PanelModel(engine: TestEngine(fail: fail), defaults: UserDefaults(suiteName: suite)!)
    }
    private func until(_ predicate: () -> Bool) async throws {
        for _ in 0..<200 {
            if predicate() { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(predicate(), "Operation did not finish")
    }

    @Test func supportsSharingTextAndRejectsInvalidLinks() {
        #expect(PanelModel.extractURL(from: "Watch this https://media.example/a?t=3 today") == "https://media.example/a?t=3")
        #expect(PanelModel.extractURL(from: "file:///Users/shared/test.mp4") == nil)
        #expect(PanelModel.extractURL(from: "https://user:pass@media.example/file") == nil)
        #expect(PanelModel.extractURL(from: "No link") == nil)
    }
    @Test func respectsRealQualityCaps() throws {
        let choices = TestEngine.formats
        #expect(try FormatRequest.video(maxHeight: 900).choose(from: choices).height == 720)
        #expect(try FormatRequest.video(maxHeight: nil).choose(from: choices).height == 2160)
        #expect(try FormatRequest.audio.choose(from: choices).kind == .audio)
        #expect(throws: QueueError.self) { try FormatRequest.video(maxHeight: 144).choose(from: choices) }
        #expect(throws: EngineError.self) { try FormatRequest.audio.choose(from: Array(choices.dropLast())) }
    }
    @Test func cancelSuppressesStaleInspection() async throws {
        let panel = makePanel()
        panel.inspect("https://media.example/")
        #expect(panel.page == .inspecting)
        panel.back()
        try await Task.sleep(for: .milliseconds(50))
        #expect(panel.page == .home)
        #expect(panel.collection == nil)
        #expect(panel.error == nil)
    }
    @Test func followsPlaylistThenBack() async throws {
        let panel = makePanel()
        panel.preferred = .hd
        panel.inspect("https://media.example/")
        try await until { panel.page == .collection }
        panel.resolve(try #require(panel.collection?.items.last))
        try await until { panel.page == .quality }
        #expect(panel.chosen?.height == 1080)
        #expect(panel.current?.id == "2")
        panel.back()
        #expect(panel.page == .collection)
        #expect(panel.chosen == nil)
        panel.back()
        #expect(panel.page == .home)
    }
    @Test func downloadsInOrderAndKeepsOnlyLocalHistory() async throws {
        let name = "dev.pocket.panel.tests." + UUID().uuidString
        let prefs = UserDefaults(suiteName: name)!
        defer { prefs.removePersistentDomain(forName: name) }
        let queue = TransferQueue(engine: TestEngine(), preferences: prefs)
        let folder = FileManager.default.temporaryDirectory
        let request = FormatRequest.video(maxHeight: 720)
        let first = TestEngine.clip(qualities: [])
        let second = TestEngine.clip("2")
        #expect(queue.enqueue([first, first, second], request: request, to: folder) == 2)
        #expect(queue.enqueue([first], request: request, to: folder) == 0)
        try await until { queue.pendingCount == 0 }
        #expect(queue.history.map(\.title) == ["Frame 2", "Frame 1"])
        #expect(queue.history.allSatisfy { $0.quality == "720p" })
        let data = try #require(prefs.data(forKey: "pocket.history"))
        #expect(!String(decoding: data, as: UTF8.self).contains("sig=private"))
        let restored = TransferQueue(engine: TestEngine(), preferences: prefs)
        #expect(restored.history.count == 2)
        restored.clearHistory()
        #expect(restored.history.isEmpty)
    }
    @Test func cancelsActiveAndWaitingJobs() async throws {
        let panel = makePanel()
        let queue = panel.queue
        queue.enqueue([TestEngine.clip(), TestEngine.clip("2"), TestEngine.clip("3")],
                      request: .audio, to: panel.folder)
        let waiting = try #require(queue.jobs.last)
        queue.cancel(waiting.id)
        queue.cancel(try #require(queue.running?.id))
        try await until { queue.pendingCount == 0 }
        #expect(queue.history.map(\.title) == ["Frame 2"])
    }
    @Test func failureDoesNotBlockQueue() async throws {
        let panel = makePanel(fail: true)
        panel.queue.enqueue([TestEngine.clip(), TestEngine.clip("2")], request: .audio, to: panel.folder)
        try await until { panel.queue.pendingCount == 0 }
        #expect(panel.queue.jobs.count == 2)
        #expect(panel.queue.jobs.allSatisfy { $0.phase == .failed(EngineError.network.localizedDescription) })
        await panel.queue.cancelAll()
        #expect(panel.queue.jobs.isEmpty)
    }
    @Test func formatsUnknownSizesAndDurations() {
        #expect(Display.time(61.8) == "1:02")
        #expect(Display.time(3721) == "1:02:01")
        #expect(Display.time(.infinity) == "—")
        #expect(Display.size(TestEngine.formats[0])?.hasPrefix("≈ ") == true)
    }
}
