import Foundation
import Testing
@testable import PocketEngine

/// This requests only MDN's publicly distributed, silent flower demonstration.
/// Run explicitly with POCKET_LIVE_MEDIA=1. Normal builds and tests stay offline.
struct LiveMediaTests {
    @Test(.enabled(if: ProcessInfo.processInfo.environment["POCKET_LIVE_MEDIA"] == "1"), .timeLimit(.minutes(2)))
    func saveMDNFlower() async throws {
        let downloader = Downloader()
        let collection = try await downloader.inspect("https://developer.mozilla.org/shared-assets/videos/flower.mp4")
        #expect(collection.items.count == 1)
        let item = try await downloader.resolve(try #require(collection.items.first))
        let quality = try #require(item.qualities.first { $0.kind == .video })
        #expect(quality.fileExtension == "mp4")
        // The silent clip still has an AAC track. A stream probe can tell us
        // which tracks exist, independent of the audible signal in them.
        #expect(item.qualities.contains { $0.kind == .audio && $0.codec == "AAC" })
        #expect(item.duration != nil)
        #expect(quality.height != nil)
        let still = try await downloader.previewImage(for: item)
        #expect(still.starts(with: [0xff, 0xd8]))
        let output = try TestFolder()
        defer { withExtendedLifetime(output) {} }
        let file = try await downloader.download(item, quality: quality, to: output.url)
        let actual = try #require(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize)
        #expect(actual > 0)
        if let bytes = quality.bytes, !quality.estimated { #expect(bytes == Int64(actual)) }
        let header = try FileHandle(forReadingFrom: file)
        defer { try? header.close() }
        let bytes = try #require(try header.read(upToCount: 12))
        #expect(String(decoding: bytes.dropFirst(4).prefix(4), as: UTF8.self) == "ftyp")
    }
}
