import Foundation
import Testing
@testable import PocketEngine

struct OutputTests {
    private func item(_ title: String) throws -> MediaItem {
        var item = MediaItem(id: "1:v1", title: title, source: "Studio", url: try Downloader.validatedURL("https://example.org/"),
                             thumbnail: nil, duration: nil, playlistIndex: 1, qualities: [])
        item.sourceID = "v1"
        return item
    }

    private func result(_ url: URL, id: String = "v1") throws -> Data {
        let path = String(decoding: try JSONEncoder().encode(url.path), as: UTF8.self)
        return Data("I|\"\(id)\"\nS|\(path)\n".utf8)
    }

    @Test func neverOverwritesAndKeepsNamesInsideTheChosenFolder() throws {
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let output = try Output(folder: folder.url)
        defer { output.removeStaging() }
        let staged = output.staging.appendingPathComponent("media.mp4")
        let existing = folder.url.appendingPathComponent("Weekend in Delhi.mp4")
        try Data("old".utf8).write(to: existing)
        try Data("new".utf8).write(to: staged)
        let saved = try output.save(result(staged), item: item("../../Weekend/in: Delhi.mp4"), kind: .video)
        #expect(saved.lastPathComponent == "Weekend in Delhi (2).mp4")
        #expect(try Data(contentsOf: existing) == Data("old".utf8))
        #expect(try Data(contentsOf: saved) == Data("new".utf8))
        #expect(saved.deletingLastPathComponent().path == folder.url.path)
    }

    @Test func truncatesLongUnicodeNamesOnCharacterBoundaries() throws {
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let output = try Output(folder: folder.url)
        defer { output.removeStaging() }
        let staged = output.staging.appendingPathComponent("media.m4a")
        try Data("new".utf8).write(to: staged)
        let saved = try output.save(result(staged), item: item(String(repeating: "東京", count: 180)), kind: .audio)
        #expect(saved.lastPathComponent.utf8.count <= 196)
        #expect(saved.lastPathComponent.hasPrefix("東京"))
        #expect(saved.pathExtension == "m4a")
    }

    @Test func rejectsMissingUnexpectedEmptyAndSymlinkedResults() throws {
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let output = try Output(folder: folder.url)
        defer { output.removeStaging() }
        let source = try item("A clip")
        let external = folder.url.appendingPathComponent("original.mp4")
        try Data("source".utf8).write(to: external)
        let nested = output.staging.appendingPathComponent("redirect.mp4")
        try FileManager.default.createSymbolicLink(at: nested, withDestinationURL: external)
        let empty = output.staging.appendingPathComponent("empty.mp4")
        try Data().write(to: empty)
        let archive = output.staging.appendingPathComponent("archive.zip")
        try Data("zip".utf8).write(to: archive)
        let staged = output.staging.appendingPathComponent("clip.mp4")
        try Data("media".utf8).write(to: staged)
        for url in [external, nested, empty, archive] {
            #expect(throws: EngineError.missingOutput) { try output.save(result(url), item: source, kind: .video) }
        }
        #expect(throws: EngineError.missingOutput) { try output.save(Data(), item: source, kind: .video) }
        #expect(throws: EngineError.sourceChanged) { try output.save(result(staged, id: "v2"), item: source, kind: .video) }
        #expect(try Data(contentsOf: external) == Data("source".utf8))
        #expect(try Data(contentsOf: staged) == Data("media".utf8))
    }
}
