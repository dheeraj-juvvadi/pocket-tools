import Foundation

/// yt-dlp restarts its percentage when a second track begins. Keep a single
/// byte-weighted progress reading for the file, without inventing missing sizes.
struct ProgressTracker {
    private let ids: [String]
    private var sizes: [Int64?]
    private var received: [Int64]
    private var finished: Set<Int> = []
    private var previous: Double?
    private var processing = false

    init(_ plan: FormatPlan) {
        ids = plan.trackIDs
        sizes = plan.sizes
        received = Array(repeating: 0, count: ids.count)
    }

    mutating func consume(_ line: String) -> TransferProgress? {
        guard !processing else { return nil }
        let fields = line.split(separator: "|", omittingEmptySubsequences: false)
        if fields.first == "X", fields.count == 3, fields[1] == "started",
           ["Merger", "ExtractAudio", "MoveFiles", "FixupM3u8", "FixupM4a", "VideoConvertor"].contains(fields[2]) {
            return finish()
        }
        guard fields.count == 8, fields[0] == "P", ["downloading", "finished"].contains(fields[1]),
              let index = ids.firstIndex(of: String(fields[2])) else { return nil }
        if let bytes = Self.bytes(fields[3]) { received[index] = max(received[index], bytes) }
        let exact = Self.bytes(fields[4])
        if fields[1] == "finished" {
            finished.insert(index)
            sizes[index] = exact ?? (received[index] > 0 ? received[index] : sizes[index])
        } else if let exact {
            sizes[index] = exact
        } else if sizes[index] == nil || ids.count == 1 {
            sizes[index] = Self.bytes(fields[5]) ?? sizes[index]
        }
        let downloaded = received.reduce(0, +)
        let total: Int64? = sizes.contains(nil) ? nil : sizes.compactMap { $0 }.reduce(0, +)
        if finished.count == ids.count {
            previous = 1
        } else if let total, total > 0 {
            let ratio = Double(downloaded) / Double(total)
            previous = max(previous ?? 0, min(0.995, ratio))
        }
        let speed = Self.number(fields[6])
        // The raw ETA only describes this track. Include outstanding tracks
        // when the other sizes are known, otherwise leave the ETA blank.
        let eta: Double?
        if finished.count == ids.count {
            eta = 0
        } else if ids.count == 1 {
            eta = Self.number(fields[7])
        } else if let speed, let total, total > downloaded {
            eta = Double(total - downloaded) / speed
        } else {
            eta = nil
        }
        return TransferProgress(
            stage: .downloading, fraction: previous, downloadedBytes: downloaded,
            totalBytes: total.map { max($0, downloaded) }, bytesPerSecond: speed, eta: eta
        )
    }

    mutating func finish() -> TransferProgress? {
        guard !processing else { return nil }
        processing = true
        let bytes = received.reduce(0, +)
        return TransferProgress(stage: .processing, fraction: nil, downloadedBytes: bytes > 0 ? bytes : nil,
                                totalBytes: nil, bytesPerSecond: nil, eta: nil)
    }

    private static func bytes(_ text: Substring) -> Int64? {
        guard let value = number(text), value >= 1 else { return nil }
        return Int64(value)
    }

    private static func number(_ text: Substring) -> Double? {
        guard let n = Double(text), n.isFinite, n > 0, n < 1e17 else { return nil }
        return n
    }
}
