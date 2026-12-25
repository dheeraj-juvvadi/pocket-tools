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
    @ObservationIgnored private var inspection: Task<Void, Never>?
    @ObservationIgnored var requestClose: (() -> Void)?
    @ObservationIgnored var chooseFolder: (() -> Void)?
    var lastBrowser: Browser?
    var input = ""
    var page = PanelPage.home
    var collection: MediaCollection?
    var current: MediaItem?
    var chosen: Quality?
    var batchIDs = Set<String>()
    var batchChoice: PreferredQuality = .best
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
        folder = defaults.string(forKey: "pocket.folder").map { URL(fileURLWithPath: $0, isDirectory: true) }
            ?? FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser
        appearance = PocketAppearance(rawValue: defaults.string(forKey: "pocket.look") ?? "") ?? .dark
        preferred = PreferredQuality(rawValue: defaults.string(forKey: "pocket.quality") ?? "") ?? .best
        revealOnFinish = defaults.bool(forKey: "pocket.reveal")
        queue.didFinish = { [weak self] file in
            if self?.revealOnFinish == true { NSWorkspace.shared.activateFileViewerSelecting([file.url]) }
        }
    }

    var canGoToCollection: Bool { (collection?.items.count ?? 0) > 1 }
    var selectable: [Quality] { current?.qualities.filter { $0.kind == chosen?.kind } ?? [] }
    var selection: Int { selectable.firstIndex { $0 == chosen } ?? 0 }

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
        collection = nil
        current = nil
        chosen = nil
        batchIDs.removeAll()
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

    func inspect(_ text: String) {
        home()
        guard let link = Self.extractURL(from: text) else {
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

    func resolve(_ item: MediaItem) {
        inspection?.cancel()
        current = item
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
        NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now)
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
        home()
        page = .inspecting
        inspection = Task { [weak self] in
            let result = await lastBrowser.address()
            guard let self, !Task.isCancelled else { return }
            guard let result else {
                self.page = .home
                self.error = "Couldn’t get the tab from \(lastBrowser.name). Copy its link and paste it here."
                return
            }
            self.inspect(result)
        }
    }
}
