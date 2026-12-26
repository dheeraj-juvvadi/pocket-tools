import Foundation
import Testing
import PocketEngine
@testable import PocketBar

private actor InspectCounter {
    private(set) var active = 0
    private(set) var highWater = 0
    private(set) var calls: [String] = []
    func start(_ link: String) {
        calls.append(link)
        active += 1
        highWater = max(active, highWater)
    }
    func end() { active -= 1 }
}

private struct LinkEngine: MediaEngine {
    let counter: InspectCounter
    let hasFFmpeg = true
    let hasYTDLP = true
    func inspect(_ link: String) async throws -> MediaCollection {
        await counter.start(link)
        do { try await Task.sleep(for: link.hasSuffix("slow") ? .milliseconds(125) : .milliseconds(12)) }
        catch { await counter.end(); throw error }
        await counter.end()
        if link.hasSuffix("broken") { throw EngineError.unsupported }
        let url = try Downloader.validatedURL(link)
        // Two independent metadata replies can have the same source ID.
        let item = MediaItem(id: "1", title: url.lastPathComponent, source: url.host ?? "", url: url,
                             thumbnail: nil, duration: nil, playlistIndex: nil, qualities: TestEngine.formats)
        return MediaCollection(title: "List", items: [item], hasMore: false)
    }
    func resolve(_ item: MediaItem) async throws -> MediaItem { item }
    func download(_ item: MediaItem, quality: Quality, to folder: URL,
                  progress: @escaping @MainActor @Sendable (TransferProgress) -> Void) async throws -> URL {
        folder.appendingPathComponent("movie.mp4")
    }
}

@MainActor
struct PastedLinksTests {
    private let slow = "https://media.example/slow"
    private let quick = "https://media.example/quick"
    private let broken = "https://media.example/broken"

    @Test func aListRequiresFullLinksAndDeduplicatesWithoutChangingOrder() {
        #expect(PanelModel.links(from: [slow,quick,slow].joined(separator: "\n \t")) == [slow,quick])
        #expect(PanelModel.links(from: "Try \(slow) or \(quick)") == [slow])
        #expect(PanelModel.links(from: "file:///tmp/private") == [])
    }

    @Test func jobsAreBoundedOrderedAndIndependent() async throws {
        let counter = InspectCounter()
        let panel = PanelModel(engine: LinkEngine(counter: counter))
        panel.inspect([slow,quick,broken,quick,"https://media.example/three"].joined(separator: "\n"))
        #expect(panel.readingLinks == 4)
        for _ in 0..<200 {
            if panel.page != .inspecting { break }
            try await Task.sleep(for: .milliseconds(8))
        }
        #expect(panel.page == .collection)
        let items = try #require(panel.collection?.items)
        #expect(items.map(\.title) == ["slow", "quick", "three"])
        #expect(Set(items.map(\.id)).count == 3)
        #expect(panel.error != nil)
        #expect(await counter.highWater <= 2)
        #expect(await counter.calls.count == 4)
        panel.toggleVisibleItems()
        #expect(panel.batchIDs.count == 3)
    }

    @Test func cancelAndTooManyLinksNeverLeaveAStaleResult() async throws {
        let counter = InspectCounter()
        let panel = PanelModel(engine: LinkEngine(counter: counter))
        panel.inspect((1...13).map { "https://media.example/\($0)" }.joined(separator: " "))
        #expect(panel.page == .home)
        #expect(panel.error?.contains("12") == true)
        #expect(await counter.calls.isEmpty)
        panel.inspect([slow,quick,broken].joined(separator: "\n"))
        panel.back()
        try await Task.sleep(for: .milliseconds(170))
        #expect(panel.page == .home)
        #expect(panel.collection == nil)
        #expect(panel.readingLinks == 0)
        #expect(await counter.active == 0)
    }
}
