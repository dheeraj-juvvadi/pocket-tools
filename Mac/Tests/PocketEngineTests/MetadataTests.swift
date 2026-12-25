import Foundation
import Testing
@testable import PocketEngine

struct MetadataTests {
    private func parse(_ fixture: String, ffmpeg: Bool = true, selected: MediaItem? = nil) throws -> MediaCollection {
        try MetadataDocument.parse(Data(fixture.utf8),
                                   page: Downloader.validatedURL("https://www.example.org/watch?v=349&list=abc"),
                                   selected: selected, hasFFmpeg: ffmpeg)
    }

    @Test(arguments: [
        "", "not a URL", "file:///tmp/movie", "ftp://example.org", "ytsearch:title", "https://",
        "javascript:alert(1)", "http://name:password@example.org/movie", "https://a@host/path",
        "https://site:65536/movie", "https://site:0/movie", "https://example.org/a\n--exec", "https://example.org/video https://example.org/b",
        "https://example.org/a\\b", "--config-location=/tmp/config", "https://%20/", "http://%2f/",
        "https://%40foo/", "https://a..b/", "https://example.org:99999999999999999999999/"
    ])
    func rejectsInvalidInput(_ value: String) {
        #expect(throws: EngineError.invalidURL) { try Downloader.validatedURL(value) }
    }

    @Test func keepsTheSignedAddressIntact() throws {
        let input = "https://example.org/a%20b.mp4?token=abc%2Bdef%3D&nested=https%3A%2F%2Fexample.org%2Ffoo#t=6"
        #expect(try Downloader.validatedURL(" \n" + input + " \t").absoluteString == input)
        #expect(try Downloader.validatedURL("https://bücher.test/ä").host == "xn--bcher-kva.test")
        #expect(try Downloader.validatedURL("http://[::1]:8765/test").port == 8765)
    }

    @Test func groupsActualResolutionsAndMergesCompatibleTracks() throws {
        let collection = try parse(#"""
        {
          "id": "clip1", "title": "A winter\n afternoon", "uploader": "Hillside Studio", "duration": "30",
          "thumbnail": "file:///tmp/image.png", "thumbnails": [{"url":"https://cdn.example.org/cover.jpg"}],
          "formats": [
            {"format_id":"storyboard", "ext":"mhtml", "vcodec":"none", "acodec":"none"},
            {"format_id":"low", "ext":"mp4", "vcodec":"avc1.002", "acodec":"aac", "height":360, "filesize":345600},
            {"format_id":"tall", "ext":"mp4", "vcodec":"avc1.1", "acodec":"mp4a", "width":720, "height":1280, "tbr":900},
            {"format_id":"vp", "ext":"webm", "vcodec":"vp09.5", "acodec":"none", "height":1080, "fps":60},
            {"format_id":"v-1.42", "ext":"mp4", "vcodec":"avc1.42", "acodec":"none", "height":"1080", "fps":60, "filesize":8105000},
            {"format_id":"a2", "ext":"webm", "vcodec":"none", "acodec":"opus", "abr":160, "filesize_approx":610000},
            {"format_id":"a1", "ext":"m4a", "vcodec":"none", "acodec":"mp4a.40.2", "abr":128, "filesize":423000},
            {"format_id":"licensed", "ext":"mp4", "vcodec":"av01", "has_drm":true, "height":2160},
            {"format_id":"img", "ext":"png", "vcodec":"png", "height":2200},
            {"format_id":"malicious]+b", "ext":"mp4", "height":4320}
          ]
        }
        """#)
        let item = try #require(collection.items.first)
        #expect(item.title == "A winter afternoon")
        #expect(item.source == "Hillside Studio")
        #expect(item.thumbnail?.absoluteString == "https://cdn.example.org/cover.jpg")
        #expect(item.qualities.map(\.label) == ["360p", "720p", "1080p", "Audio"])
        let low = try #require(item.qualities.first { $0.height == 360 })
        #expect(low.bytes == 345_600)
        #expect(!low.estimated)
        let tall = try #require(item.qualities.first { $0.height == 720 })
        #expect(tall.bytes == 3_375_000)
        #expect(tall.estimated)
        let high = try #require(item.qualities.first { $0.height == 1080 })
        #expect(high.bytes == 8_528_000)
        #expect(high.estimated)
        #expect(high.fileExtension == "mp4")
        #expect(high.plan?.trackIDs == ["v-1.42", "a1"])
        #expect(high.codec == "H.264")
        #expect(high.fps == 60)
        #expect(item.qualities.last?.codec == "AAC")
    }

    @Test func withoutFFmpegDoesNotOfferASilentCopyWhenAudioExists() throws {
        let item = try #require(try parse(#"""
        {
          "formats": [
            {"format_id":1,"ext":"mp4","vcodec":"avc1","acodec":"none","height":1080},
            {"format_id":2,"ext":"mp4","vcodec":"avc1","acodec":"aac","height":540},
            {"format_id":3,"ext":"m4a","vcodec":"none","acodec":"mp4a"}
          ]
        }
        """#, ffmpeg: false).items.first)
        #expect(item.qualities.map(\.label) == ["540p", "Audio"])
        #expect(item.qualities.allSatisfy { $0.plan?.requiresFFmpeg == false })
        #expect(item.source == "example.org")
    }

    @Test func nativeAudioWithoutACompanionIsNotReencoded() throws {
        let result = try parse(#"""
        {"title":"Field recording","formats":[{"format_id":"audio","ext":"flac","vcodec":"none","acodec":"flac","filesize":465517}]}
        """#, ffmpeg: false)
        let quality = try #require(result.items.first?.qualities.first)
        #expect(quality.kind == .audio)
        #expect(quality.fileExtension == "flac")
        #expect(quality.plan?.extractAudio == false)
        #expect(quality.bytes == 465_517)
    }

    @Test func extractsTheBestSoundWithoutPullingExtraVideoData() throws {
        let result = try parse(#"""
        {"duration": 20, "formats":[
            {"format_id":"low","ext":"mp4","acodec":"mp4a","height":240,"abr":64,"filesize":1000000},
            {"format_id":"mid","ext":"mp4","acodec":"mp4a","height":720,"abr":192,"filesize":4000000},
            {"format_id":"high","ext":"mp4","acodec":"mp4a","height":1080,"abr":192,"filesize":8000000}
        ]}
        """#)
        let audio = try #require(result.items.first?.qualities.last)
        #expect(audio.plan?.trackIDs == ["mid"])
        #expect(audio.bytes == 480_000)
        #expect(audio.estimated)
        #expect(audio.plan?.sizes == [4_000_000])
    }

    @Test func handlesFlatPlaylistHolesAndRetainsOriginalPosition() throws {
        let flat = try parse(#"""
        {
          "title":"Cooking series","playlist_count":128,
          "entries":[ null, {"id":"hidden","availability":"private"},
                      {"id":"v3","title":"Make pasta","duration":120,"uploader":"Cook"},
                      {"id":"v3","title":"Make pasta","duration":120,"uploader":"Cook"} ]
        }
        """#)
        #expect(flat.hasMore)
        #expect(flat.items.map(\.playlistIndex) == [3, 4])
        #expect(Set(flat.items.map(\.id)).count == 2)
        let picked = try #require(flat.items.first)
        #expect(picked.qualities.isEmpty)
        let full = try parse(#"""
        {"entries":[{"id":"v3","playlist_index":3,"formats":[{"format_id":"0","ext":"mp4","height":480}]}]}
        """#, selected: picked)
        let item = try #require(full.items.first)
        #expect(item.id == picked.id)
        #expect(item.playlistIndex == 3)
        #expect(item.source == "Cook")
        #expect(item.duration == 120)
        #expect(item.title == "Make pasta")
        #expect(item.qualities.first?.height == 480)
        #expect(throws: EngineError.sourceChanged) {
            try parse(#"{"entries":[{"id":"v4","playlist_index":3}]}"#, selected: picked)
        }
        #expect(throws: EngineError.sourceChanged) {
            try parse(#"{"entries":[{"id":"v3","playlist_index":2}]}"#, selected: picked)
        }
    }

    @Test func capsLargeCollections() throws {
        let entries = (1...105).map { "{\"id\":\"v\($0)\",\"title\":\"Clip \($0)\"}" }.joined(separator: ",")
        let page = try parse("{\"entries\":[\(entries)]}")
        #expect(page.items.count == 100)
        #expect(page.hasMore)
        #expect(page.items.last?.playlistIndex == 100)
    }

    @Test func rejectsProtectedLiveEmptyAndUnusableEntries() {
        let cases: [(String, EngineError)] = [
            (#"{"is_live":true}"#, .liveStream),
            (#"{"live_status":"is_upcoming"}"#, .liveStream),
            (#"{"_has_drm":true}"#, .protectedContent),
            (#"{"formats":[{"format_id":"1","ext":"mp4","has_drm":true}]}"#, .protectedContent),
            (#"{"formats":[{"format_id":"1","ext":"app"}]}"#, .noMedia),
            (#"{"availability":"private"}"#, .privateContent),
            (#"{"entries":[]}"#, .noMedia),
            ("broken", .metadata),
            (#"{"formats":[{"format_id":"best/other","ext":"mp4"}]}"#, .noMedia)
        ]
        for (json, failure) in cases { #expect(throws: failure) { try parse(json) } }
    }

    @Test func errorsDoNotEchoSignedAddresses() {
        let error = EngineError.classify("ERROR: Unsupported URL: https://site.example/a?token=private", fallback: .metadata)
        #expect(error == .unsupported)
        #expect(!error.localizedDescription.contains("token"))
        #expect(EngineError.classify("HTTP Error 429: Too Many Requests", fallback: .metadata) == .rateLimited)
        #expect(EngineError.classify("DRM protected", fallback: .metadata) == .protectedContent)
        #expect(EngineError.classify("No space left on device", fallback: .transfer) == .storageFull)
        #expect(EngineError.classify("Requested format is not available.", fallback: .metadata) == .sourceChanged)
    }

    @Test func missingToolsAreActionable() async {
        let engine = Downloader(directories: [])
        #expect(!engine.hasFFmpeg && !engine.hasYTDLP)
        await #expect(throws: EngineError.missingYTDLP) { try await engine.inspect("https://example.org/") }
    }
}
