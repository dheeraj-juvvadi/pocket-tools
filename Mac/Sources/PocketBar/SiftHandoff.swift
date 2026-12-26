import AppKit
import PocketEngine

/// Optional, local handoff. Only offer a saved, compatible movie to a Sift build that accepts files.
@MainActor
enum SiftHandoff {
    static let identifier = "dev.dheeraj.sift"

    static func supports(_ url: URL) -> Bool {
        FolderAccess.permits(url) && ["mp4", "mov", "m4v", "mpg", "mpeg", "avi", "3gp"].contains(url.pathExtension.lowercased())
    }

    static func canReceive(_ info: [String: Any]?) -> Bool {
        guard info?["CFBundleIdentifier"] as? String == identifier,
              let types = info?["CFBundleDocumentTypes"] as? [[String: Any]] else { return false }
        return types.contains { ($0["LSItemContentTypes"] as? [String])?.contains("public.movie") == true }
    }

    private static var lastLookup: ContinuousClock.Instant?
    private static var cachedApplication: URL?

    static func installedApplication() -> URL? {
        // One lookup covers the whole history when the popover appears.
        if let lastLookup, lastLookup.duration(to: .now) < .seconds(5) { return cachedApplication }
        lastLookup = .now
        let locations = FileManager.default.urls(for: .applicationDirectory, in: [.userDomainMask, .localDomainMask])
        let conventional = locations.map { $0.appendingPathComponent("Sift.app", isDirectory: true) }
        let registered = NSWorkspace.shared.urlForApplication(withBundleIdentifier: identifier)
        cachedApplication = (conventional + [registered].compactMap { $0 }).first { canReceive(Bundle(url: $0)?.infoDictionary) }
        return cachedApplication
    }

    static func send(_ video: URL, to application: URL) async throws {
        guard supports(video), let values = try? video.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
              values.isRegularFile == true, values.isSymbolicLink != true else { throw CocoaError(.fileReadNoSuchFile) }
        let config = NSWorkspace.OpenConfiguration()
        config.activates = true
        _ = try await NSWorkspace.shared.open([video], withApplicationAt: application, configuration: config)
    }
}
