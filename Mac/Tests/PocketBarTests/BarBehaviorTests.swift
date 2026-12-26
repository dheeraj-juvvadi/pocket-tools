import Foundation
import AVFAudio
import PocketEngine
import Testing
@testable import PocketBar

struct BarBehaviorTests {
    @Test(arguments: [2, 3, 4, 6, 8, 10, 13, 20])
    func qualityScalePlacesEveryChoiceUnderItsLabel(count: Int) {
        let scale = QualityScale(width: 396, count: count)
        #expect(scale.index(at: -200) == 0)
        #expect(scale.index(at: 1_500) == count - 1)
        for i in 0..<count {
            let point = scale.label(at: i)
            #expect(scale.index(at: point.x) == i)
            #expect((24...372).contains(point.x))
            #expect((18...(QualityScale.height - 12)).contains(point.y))
            let labels = scale.visibleLabels(selected: i)
            #expect(labels.contains(i))
            let sorted = labels.sorted().map { scale.label(at: $0).x }
            for (a, b) in zip(sorted, sorted.dropFirst()) { #expect(b - a >= 38) }
        }
    }

    @Test @MainActor func onlySavedMoviesOfferTheOptionalLibraryHandoff() async throws {
        let file = URL(fileURLWithPath: "/tmp/A walk #2.MP4")
        #expect(SiftHandoff.supports(file))
        #expect(!SiftHandoff.supports(URL(string: "https://example.org/watch.mp4")!))
        #expect(!SiftHandoff.supports(file.appendingPathExtension("part")))
        #expect(!SiftHandoff.supports(file.deletingPathExtension().appendingPathExtension("m4a")))
        var details: [String: Any] = ["CFBundleIdentifier": SiftHandoff.identifier]
        #expect(!SiftHandoff.canReceive(details))
        details["CFBundleDocumentTypes"] = [["LSItemContentTypes": ["public.movie", "public.image"]]]
        #expect(SiftHandoff.canReceive(details))
        details["CFBundleIdentifier"] = "org.example.wrongapp"
        #expect(!SiftHandoff.canReceive(details))
        let missing = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        do {
            try await SiftHandoff.send(missing, to: missing)
            Issue.record("The movie is missing")
        } catch let error as CocoaError {
            #expect(error.code == .fileReadNoSuchFile)
        }
    }

    @Test func genuineFormatDetails() {
        let audio = Quality(id: "audio", kind: .audio, label: "Audio", height: nil, fps: nil,
                            fileExtension: "m4a", codec: "AAC", bytes: nil, estimated: false, audioBitrate: 255.9)
        #expect(audio.readout.value == "256")
        #expect(audio.readout.unit == "kbps")
        #expect(audio.facts.contains("AAC"))
        #expect(Display.size(audio) == nil)
        let unknown = Quality(id: "source", kind: .audio, label: "Audio", height: nil, fps: nil,
                              fileExtension: "mp3", codec: "MP3", bytes: nil, estimated: false)
        #expect(unknown.readout.value == "MP3")
        #expect(unknown.facts == "Audio only")
        let film = Quality(id: "film", kind: .video, label: "2160p", height: 2160, fps: 23.976,
                           fileExtension: "mp4", codec: "HEVC", bytes: 1_000_000, estimated: true)
        #expect(film.shortLabel == "4K")
        #expect(film.readout.value + film.readout.unit == "4K")
        #expect(film.facts.contains("fps"))
        #expect(Display.size(film)?.hasPrefix("≈ ") == true)
    }

    @Test func browserSelectionAndPrivacyBoundaries() throws {
        let safari = try #require(Browser.supported.first { $0.name == "Safari" })
        let chrome = try #require(Browser.supported.first { $0.name == "Chrome" })
        #expect(Browser.preferred(in: [safari, chrome], frontmost: chrome.id, previous: safari) == chrome)
        #expect(Browser.preferred(in: [safari, chrome], frontmost: nil, previous: chrome) == chrome)
        #expect(Browser.preferred(in: [safari], frontmost: nil, previous: chrome) == safari)
        #expect(Browser.preferred(in: [], frontmost: safari.id, previous: safari) == nil)
        #expect(safari.script.contains("URL of current tab of front window"))
        #expect(chrome.script.contains("URL of active tab of front window"))
        let address = "https://media.example/a?title=April%20Rain&frame=3"
        #expect(try safari.parse(Data((address + "\n").utf8)) == address)
        #expect(throws: Browser.TabError.permission(chrome.name)) { try chrome.parse(Data("pocket-error:-1743".utf8)) }
        for invalid in ["", "file:///tmp/movie.mov", "chrome://settings", "https://user:secret@media.example/", "about:blank"] {
            #expect(throws: Browser.TabError.noPage(safari.name)) { try safari.parse(Data(invalid.utf8)) }
        }
        #expect(throws: Browser.TabError.unavailable(safari.name)) { try safari.parse(Data(count: 65_537)) }
    }

    @Test @MainActor func destinationAndPreferencesSurviveRelaunch() throws {
        let suite = "dev.pocket.bar.preference.tests." + UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let original = PanelModel(engine: TestEngine(), defaults: defaults)
        #expect(original.appearance == .system)
        #expect(original.completionSound == .quiet)
        #expect(original.touchFeedback)
        #expect(!original.revealOnFinish)
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("Cameras & Film", isDirectory: true)
        original.folder = folder
        original.preferred = .compact
        original.completionSound = .iris
        original.touchFeedback = false
        original.revealOnFinish = true
        original.appearance = .light
        let restored = PanelModel(engine: TestEngine(), defaults: defaults)
        #expect(restored.folder.path == folder.path)
        #expect(restored.preferred == .compact)
        #expect(restored.completionSound == .iris)
        #expect(!restored.touchFeedback)
        #expect(restored.revealOnFinish)
        #expect(restored.appearance == .light)
    }

    @Test func voiceSamplesAreReadableAndShuffleCannotRepeat() throws {
        #expect(CompletionSound.voices.count == 9)
        #expect(CompletionSound.quiet.url == nil)
        #expect(CompletionSound.shuffle.url == nil)
        for voice in CompletionSound.voices + [.pop] {
            let url = try #require(voice.url)
            let file = try AVAudioFile(forReading: url)
            let duration = Double(file.length) / file.fileFormat.sampleRate
            #expect(duration > 0.05 && duration < 3.0)
            #expect(CompletionSound.shuffle.next(excluding: voice) != voice)
        }
    }

    @Test @MainActor func keyboardAndModeChoiceStayInBounds() throws {
        let suite = "dev.pocket.bar.selection.tests." + UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = PanelModel(engine: TestEngine(), defaults: defaults)
        model.current = TestEngine.clip()
        model.chosen = TestEngine.formats[0]
        model.stepQuality(-1)
        #expect(model.chosen?.height == 360)
        model.stepQuality(1)
        #expect(model.chosen?.height == 720)
        model.chooseKind(.audio)
        #expect(model.chosen?.kind == .audio)
        model.stepQuality(1)
        #expect(model.chosen?.kind == .audio)
        model.chooseKind(.video)
        #expect(model.chosen?.height == 720)
        model.stepQuality(99)
        #expect(model.chosen?.height == 2160)
    }

    @Test @MainActor func selectingFilteredVideosKeepsOtherPicks() throws {
        let suite = "dev.pocket.bar.filter.tests." + UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = PanelModel(engine: TestEngine(), defaults: defaults)
        let items = (1...12).map { TestEngine.clip(String($0)) }
        model.collection = MediaCollection(title: "Footage", items: items, hasMore: false)
        model.toggleBatch(items[1])
        model.search = "frame 1"
        #expect(model.filteredItems.count == 4)
        model.toggleVisibleItems()
        #expect(model.batchIDs == ["1", "2", "10", "11", "12"])
        model.toggleVisibleItems()
        #expect(model.batchIDs == ["2"])
        model.home()
        #expect(model.batchIDs.isEmpty)
        #expect(model.search.isEmpty)
    }

    @Test @MainActor func dismissingAPopoverKeepsTheQueueAlive() async throws {
        let suite = "dev.pocket.bar.lifecycle.tests." + UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = PanelModel(engine: TestEngine(), defaults: defaults)
        var closed = false
        model.requestClose = { closed = true }
        model.queue.enqueue([TestEngine.clip()], request: .video(maxHeight: 720), to: model.folder)
        model.back()
        #expect(closed)
        #expect(model.queue.pendingCount == 1)
        for _ in 0..<50 where model.queue.pendingCount > 0 { try await Task.sleep(for: .milliseconds(20)) }
        #expect(model.queue.history.first?.quality == "720p")
        model.queue.enqueue([TestEngine.clip("2")], request: .audio, to: model.folder)
        await model.prepareToQuit()
        #expect(model.queue.pendingCount == 0)
        #expect(model.queue.history.count == 1)
    }
}
