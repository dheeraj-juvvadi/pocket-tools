import AppKit
import Foundation
import Observation
import PocketEngine

enum PanelPage: Hashable {
    case home, inspecting, collection, resolving, quality, transfers, preferences
}

enum PocketAppearance: String, CaseIterable {
    case dark = "Dark", light = "Light", system = "System"
}

enum PreferredQuality: String, CaseIterable {
    case best = "Best available", hd = "1080p", compact = "720p", audio = "Audio"

    func preferred(in formats: [Quality]) -> Quality? {
        if self == .audio, let audio = formats.last(where: { $0.kind == .audio }) { return audio }
        let videos = formats.filter { $0.kind == .video }
        if self == .hd || self == .compact {
            let limit = self == .hd ? 1080 : 720
            if let chosen = videos.last(where: { ($0.height ?? Int.max) <= limit }) { return chosen }
            return videos.first ?? formats.last
        }
        return videos.last ?? formats.last
    }
}

@Observable @MainActor
final class PanelModel {
    let engine: any MediaEngine
    let queue: TransferQueue
    private let defaults: UserDefaults
    @ObservationIgnored private let sound = CompletionPlayer()
    var completionSound: CompletionSound {
        didSet {
            defaults.set(completionSound.rawValue, forKey: "pocket.sound")
            if completionSound == .quiet { sound.stop() }
        }
    }
    var touchFeedback: Bool { didSet { defaults.set(touchFeedback, forKey: "pocket.touch") } }
    @ObservationIgnored private var inspection: Task<Void, Never>?
    @ObservationIgnored var requestClose: (() -> Void)?
    @ObservationIgnored var chooseFolder: (() -> Void)?
    var lastBrowser: Browser?
    var browsers: [Browser] = []
    var focusRequest = 0
    var input = ""
    var readingLinks = 0
    var readCount = 0
    private var multipleSources = false
    var page = PanelPage.home
    var collection: MediaCollection?
    var current: MediaItem?
    var chosen: Quality?
    var batchIDs = Set<String>()
    var selectingBatch = false
    var search = ""
    var batchChoice: PreferredQuality = .best
    private var videoChoice: Quality?
    var error: String?
    var returnPage: PanelPage = .home
    var folder: URL { didSet { defaults.set(folder.path, forKey: "pocket.folder") } }
    var appearance: PocketAppearance { didSet { defaults.set(appearance.rawValue, forKey: "pocket.look") } }
    var preferred: PreferredQuality { didSet { defaults.set(preferred.rawValue, forKey: "pocket.quality") } }
    var revealOnFinish: Bool { didSet { defaults.set(revealOnFinish, forKey: "pocket.reveal") } }

    init(engine: any MediaEngine = Downloader(), defaults: UserDefaults = .standard) {
        self.engine = engine
        self.defaults = defaults
        self.queue = TransferQueue(engine: engine, preferences: defaults)
        completionSound = CompletionSound(rawValue: defaults.string(forKey: "pocket.sound") ?? "") ?? .quiet
        touchFeedback = defaults.object(forKey: "pocket.touch") as? Bool ?? true
        folder = defaults.string(forKey: "pocket.folder").flatMap {
            guard $0.hasPrefix("/") else { return nil }
            let saved = URL(fileURLWithPath: $0, isDirectory: true)
            return FolderAccess.permits(saved) ? saved : nil
        }
            ?? FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser
        appearance = PocketAppearance(rawValue: defaults.string(forKey: "pocket.look") ?? "") ?? .system
        preferred = PreferredQuality(rawValue: defaults.string(forKey: "pocket.quality") ?? "") ?? .best
        revealOnFinish = defaults.bool(forKey: "pocket.reveal")
        queue.didFinish = { [weak self] file in
            guard let self else { return }
            self.sound.play(self.completionSound)
            if self.revealOnFinish && FolderAccess.permits(file.url) { NSWorkspace.shared.activateFileViewerSelecting([file.url]) }
        }
    }

    var canGoToCollection: Bool { (collection?.items.count ?? 0) > 1 || multipleSources && collection != nil }
    var selectable: [Quality] { current?.qualities.filter { $0.kind == chosen?.kind } ?? [] }
    var selection: Int { selectable.firstIndex { $0 == chosen } ?? 0 }
    var filteredItems: [MediaItem] {
        let items = collection?.items ?? []
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        return query.isEmpty ? items : items.filter {
            $0.title.localizedCaseInsensitiveContains(query) || $0.source.localizedCaseInsensitiveContains(query)
        }
    }

    func previewSound() {
        if !sound.play(completionSound, preview: true) { error = "The selected sound could not be played." }
    }

    func updateBrowsers() {
        browsers = Browser.running
        lastBrowser = Browser.preferred(in: browsers, frontmost: NSWorkspace.shared.frontmostApplication?.bundleIdentifier,
                                        previous: lastBrowser)
    }

    func back() {
        error = nil
        switch page {
        case .preferences, .transfers: page = returnPage
        case .resolving, .quality:
            inspection?.cancel()
            if canGoToCollection { page = .collection; current = nil; chosen = nil }
            else { home() }
        case .collection, .inspecting: home()
        case .home: requestClose?()
        }
    }

    func go(to destination: PanelPage) {
        error = nil
        if page == .resolving || page == .inspecting { back() }
        if page != .preferences && page != .transfers { returnPage = page }
        page = destination
    }

    func home(resetInput: Bool = false) {
        inspection?.cancel()
        page = .home
        readingLinks = 0
        readCount = 0
        multipleSources = false
        collection = nil
        current = nil
        chosen = nil
        batchIDs.removeAll()
        selectingBatch = false
        search = ""
        videoChoice = nil
        batchChoice = preferred
        if resetInput { input = "" }
        error = nil
    }

    func paste() {
        let text = NSPasteboard.general.string(forType: .string) ?? ""
        inspect(text)
    }

    static func extractURL(from text: String) -> String? {
        guard text.utf8.count <= 65_536 else { return nil }
        if let direct = try? Downloader.validatedURL(text) { return direct.absoluteString }
        guard let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue) else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        for match in detector.matches(in: text, range: range) {
            guard let matchRange = Range(match.range, in: text) else { continue }
            if let link = try? Downloader.validatedURL(String(text[matchRange])) { return link.absoluteString }
        }
        return nil
    }

    /// A pasted list must contain only links. Prose such as a sharing message still chooses just its first URL.
    static func links(from text: String) -> [String] {
        guard text.utf8.count <= 65_536 else { return [] }
        let parts = text.split(whereSeparator: \.isWhitespace)
        if parts.count > 1 {
            var urls: [String] = []
            var seen = Set<String>()
            for part in parts {
                guard let link = try? Downloader.validatedURL(String(part)) else {
                    return extractURL(from: text).map { [$0] } ?? []
                }
                if seen.insert(link.absoluteString).inserted { urls.append(link.absoluteString) }
            }
            return urls
        }
        return extractURL(from: text).map { [$0] } ?? []
    }

    func inspect(_ text: String) {
        home()
        let links = Self.links(from: text)
        if links.count > 12 {
            error = "Paste up to 12 links at a time."
            return
        }
        if links.count > 1 {
            inspectList(links)
            return
        }
        guard let link = links.first else {
            error = "No video link found. Paste a full http or https address."
            return
        }
        input = link
        page = .inspecting
        inspection = Task { [weak self, engine] in
            do {
                let result = try await engine.inspect(link)
                try Task.checkCancellation()
                guard let self, let first = result.items.first else { throw EngineError.noMedia }
                self.collection = result
                if result.items.count == 1 { self.resolve(first) }
                else { self.page = .collection }
            } catch {
                guard !Task.isCancelled else { return }
                self?.page = .home
                self?.error = error.localizedDescription
            }
        }
    }

    private func inspectList(_ links: [String]) {
        input = links.joined(separator: " ")
        page = .inspecting
        readingLinks = links.count
        multipleSources = true
        inspection = Task { [weak self, engine] in
            var groups = Array<MediaCollection?>(repeating: nil, count: links.count)
            await withTaskGroup(of: (Int, MediaCollection?).self) { group in
                func enqueue(_ index: Int) {
                    let link = links[index]
                    group.addTask {
                        if Task.isCancelled { return (index, nil) }
                        return (index, try? await engine.inspect(link))
                    }
                }
                let active = min(2, links.count)
                for i in 0..<active { enqueue(i) }
                var next = active
                while let (index, result) = await group.next() {
                    guard !Task.isCancelled else { group.cancelAll(); return }
                    groups[index] = result
                    self?.readCount += 1
                    if next < links.count { enqueue(next); next += 1 }
                }
            }
            guard let self, !Task.isCancelled else { return }
            self.readingLinks = 0
            var items: [MediaItem] = []
            var unavailable = 0
            var limited = false
            for (index, list) in groups.enumerated() {
                guard let list, !list.items.isEmpty else { unavailable += 1; continue }
                limited = limited || list.hasMore
                for var clip in list.items {
                    clip.id = "link-\(index):\(clip.id)"
                    items.append(clip)
                }
            }
            guard !items.isEmpty else {
                self.page = .home
                self.error = self.engine.hasYTDLP ? "No supported media found in these links." : EngineError.missingYTDLP.localizedDescription
                return
            }
            self.collection = MediaCollection(title: "\(links.count) pasted links", items: items, hasMore: limited)
            if unavailable > 0 {
                self.error = unavailable == 1 ? "One link didn’t return any media." : "\(unavailable) links didn’t return media."
            }
            self.page = .collection
        }
    }

    func resolve(_ item: MediaItem) {
        inspection?.cancel()
        current = item
        videoChoice = nil
        chosen = nil
        page = .resolving
        error = nil
        inspection = Task { [weak self, engine] in
            do {
                let resolved = try await engine.resolve(item)
                try Task.checkCancellation()
                guard let self, let quality = self.preferred.preferred(in: resolved.qualities)
                else { throw EngineError.noMedia }
                self.current = resolved
                self.chosen = quality
                self.page = .quality
            } catch {
                guard let self, !Task.isCancelled else { return }
                self.page = self.canGoToCollection ? .collection : .home
                self.error = error.localizedDescription
            }
        }
    }

    func choose(_ index: Int) {
        let choices = selectable
        guard choices.indices.contains(index), choices[index] != chosen else { return }
        chosen = choices[index]
        if touchFeedback { NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now) }
    }

    func stepQuality(_ step: Int) {
        guard selectable.count > 1 else { return }
        choose(max(0, min(selectable.count - 1, selection + step)))
    }

    func prepareToQuit() async {
        let worker = inspection
        home()
        await worker?.value
        await queue.cancelAll()
        sound.stop()
    }

    func chooseKind(_ kind: Quality.Kind) {
        guard let current, chosen?.kind != kind else { return }
        let options = current.qualities.filter { $0.kind == kind }
        guard let fallback = preferred.preferred(in: options) else { return }
        if chosen?.kind == .video { videoChoice = chosen }
        chosen = kind == .video ? (videoChoice ?? fallback) : fallback
    }

    func toggleVisibleItems() {
        let visible = Set(filteredItems.map(\.id))
        if visible.isSubset(of: batchIDs) { batchIDs.subtract(visible) }
        else { batchIDs.formUnion(visible) }
    }

    func toggleBatch(_ item: MediaItem) {
        if !batchIDs.insert(item.id).inserted { batchIDs.remove(item.id) }
    }

    func startSelected() {
        guard let current, let chosen else { return }
        start([current], request: .exact(chosen))
    }

    func startBatch() {
        let selection = collection?.items.filter { batchIDs.contains($0.id) } ?? []
        guard !selection.isEmpty else { return }
        let request: FormatRequest = switch batchChoice {
        case .audio: .audio
        case .best: .video(maxHeight: nil)
        case .compact: .video(maxHeight: 720)
        case .hd: .video(maxHeight: 1080)
        }
        start(selection, request: request)
    }

    private func start(_ items: [MediaItem], request: FormatRequest) {
        let count = queue.enqueue(items, request: request, to: folder)
        home(resetInput: true)
        go(to: .transfers)
        if count == 0 { error = "Already in the queue." }
    }

    func browserLink() {
        guard let lastBrowser else { error = "Open a video in a supported browser first."; return }
        guard Browser.running.contains(lastBrowser) else {
            updateBrowsers()
            error = "Open \(lastBrowser.name) or paste a video link."
            return
        }
        home()
        input = ""
        page = .inspecting
        inspection = Task { [weak self] in
            do {
                let result = try await lastBrowser.address()
                try Task.checkCancellation()
                self?.inspect(result)
            } catch {
                guard let self, !Task.isCancelled else { return }
                self.page = .home
                self.error = error.localizedDescription
            }
        }
    }
}
