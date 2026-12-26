import Foundation
import Observation
import PocketEngine

protocol MediaEngine: Sendable {
    var hasYTDLP: Bool { get }
    var hasFFmpeg: Bool { get }
    func inspect(_ pasted: String) async throws -> MediaCollection
    func resolve(_ item: MediaItem) async throws -> MediaItem
    func download(_ item: MediaItem, quality: Quality, to folder: URL,
                  progress: @escaping @MainActor @Sendable (TransferProgress) -> Void) async throws -> URL
}

extension Downloader: MediaEngine {}

struct SavedFile: Codable, Identifiable, Equatable {
    let id: UUID
    let url: URL
    let title: String
    let quality: String
    let savedAt: Date

    var exists: Bool { FolderAccess.permits(url) && FileManager.default.fileExists(atPath: url.path) }
}

enum FormatRequest: Hashable {
    case exact(Quality)
    case video(maxHeight: Int?)
    case audio

    var label: String {
        switch self {
        case .exact(let quality): quality.label
        case .video(let cap): cap.map { "Up to \($0)p" } ?? "Best available"
        case .audio: "Audio"
        }
    }

    func choose(from choices: [Quality]) throws -> Quality {
        switch self {
        case .exact(let value):
            guard let match = choices.first(where: { $0.id == value.id && $0.kind == value.kind })
            else { throw EngineError.sourceChanged }
            return match
        case .audio:
            guard let result = choices.last(where: { $0.kind == .audio }) else { throw EngineError.missingAudio }
            return result
        case .video(let cap):
            let videos = choices.filter { $0.kind == .video }
            guard let cap else {
                guard let result = videos.last else { throw EngineError.noMedia }
                return result
            }
            guard let result = videos.last(where: { ($0.height ?? Int.max) <= cap })
            else { throw QueueError.noMatch(cap) }
            return result
        }
    }
}

enum QueueError: LocalizedError {
    case noMatch(Int)
    var errorDescription: String? {
        switch self {
        case .noMatch(let height): "Nothing at or below \(height)p. Choose a different quality."
        }
    }
}

struct Transfer: Identifiable {
    enum Phase: Equatable {
        case queued, preparing, transferring(TransferProgress), cancelling, failed(String)
        var pending: Bool {
            if case .failed = self { return false }
            return true
        }
    }

    let id = UUID()
    var item: MediaItem
    let request: FormatRequest
    let folder: URL
    var phase: Phase = .queued
    var selected: Quality?
}

@MainActor @Observable
final class TransferQueue {
    private(set) var jobs: [Transfer] = []
    private(set) var history: [SavedFile]
    private let engine: any MediaEngine
    private let preferences: UserDefaults
    @ObservationIgnored private var current: Task<Void, Never>?
    @ObservationIgnored var didChange: (() -> Void)?
    @ObservationIgnored var didFinish: ((SavedFile) -> Void)?

    init(engine: any MediaEngine, preferences: UserDefaults) {
        self.engine = engine
        self.preferences = preferences
        let history = preferences.data(forKey: "pocket.history")
            .flatMap { try? JSONDecoder().decode([SavedFile].self, from: $0) } ?? []
        self.history = Array(history.prefix(40).filter { FolderAccess.permits($0.url) })
    }

    var pendingCount: Int { jobs.filter(\.phase.pending).count }
    var running: Transfer? { jobs.first { $0.phase.pending } }

    @discardableResult
    func enqueue(_ items: [MediaItem], request: FormatRequest, to folder: URL) -> Int {
        var added = 0
        for item in items {
            guard !jobs.contains(where: {
                $0.phase.pending && $0.item.url == item.url && $0.item.playlistIndex == item.playlistIndex
                    && $0.request == request && $0.folder == folder
            }) else { continue }
            jobs.append(Transfer(item: item, request: request, folder: folder))
            added += 1
        }
        runNext()
        return added
    }

    func cancel(_ id: UUID) {
        guard let index = jobs.firstIndex(where: { $0.id == id }) else { return }
        switch jobs[index].phase {
        case .queued, .failed:
            jobs.remove(at: index)
        case .preparing, .transferring, .cancelling:
            jobs[index].phase = .cancelling
            current?.cancel()
        }
        didChange?()
    }

    func retry(_ id: UUID, folder: URL? = nil) {
        guard let index = jobs.firstIndex(where: { $0.id == id }), case .failed = jobs[index].phase else { return }
        let job = jobs.remove(at: index)
        enqueue([job.item], request: job.request, to: folder ?? job.folder)
    }

    func cancelAll() async {
        let task = current
        jobs.removeAll()
        task?.cancel()
        await task?.value
        didChange?()
    }

    func forget(_ id: UUID) {
        history.removeAll { $0.id == id }
        storeHistory()
    }

    func clearHistory() {
        history.removeAll()
        storeHistory()
    }

    private func storeHistory() {
        // Persist the local output only. Signed links, selection metadata and thumbnails stay in memory.
        preferences.set(try? JSONEncoder().encode(history), forKey: "pocket.history")
    }

    private func runNext() {
        defer { didChange?() }
        guard current == nil, let index = jobs.firstIndex(where: { $0.phase == .queued }) else { return }
        jobs[index].phase = .preparing
        let job = jobs[index]
        current = Task { [weak self, engine] in
            guard let self else { return }
            defer {
                self.current = nil
                self.runNext()
            }
            do {
                try Task.checkCancellation()
                let item = try await engine.resolve(job.item)
                try Task.checkCancellation()
                let format = try job.request.choose(from: item.qualities)
                self.change(job.id) { $0.item = item; $0.selected = format }
                let output = try await engine.download(item, quality: format, to: job.folder) { [weak self] progress in
                    guard let self, !Task.isCancelled else { return }
                    self.change(job.id) { job in
                        if job.phase != .cancelling { job.phase = .transferring(progress) }
                    }
                    self.didChange?()
                }
                let result = SavedFile(id: job.id, url: output, title: item.title,
                                       quality: format.label, savedAt: .now)
                self.jobs.removeAll { $0.id == job.id }
                self.history.removeAll { $0.url == result.url }
                self.history.insert(result, at: 0)
                self.history = Array(self.history.prefix(40))
                self.storeHistory()
                self.didFinish?(result)
            } catch {
                if error is CancellationError || Task.isCancelled {
                    self.jobs.removeAll { $0.id == job.id }
                } else {
                    self.change(job.id) { $0.phase = .failed(error.localizedDescription) }
                }
            }
        }
    }

    private func change(_ id: UUID, update: (inout Transfer) -> Void) {
        if let index = jobs.firstIndex(where: { $0.id == id }) { update(&jobs[index]) }
    }
}

enum Display {
    static func time(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0, seconds <= 31_536_000 else { return "—" }
        let value = Int(seconds.rounded())
        return value >= 3600
            ? String(format: "%d:%02d:%02d", value / 3600, value / 60 % 60, value % 60)
            : String(format: "%d:%02d", value / 60, value % 60)
    }

    static func bytes(_ count: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: max(0, count), countStyle: .file)
    }

    static func size(_ quality: Quality) -> String? {
        quality.bytes.map { (quality.estimated ? "≈ " : "") + bytes($0) }
    }
}
