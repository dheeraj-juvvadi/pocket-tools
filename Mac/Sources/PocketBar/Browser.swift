import AppKit
import Foundation
import PocketEngine

/// The menu lists running applications only. Tab access is an explicit action.
struct Browser: Identifiable, Sendable, Equatable {
    let id: String
    let name: String
    private let safari: Bool

    private init(_ id: String, _ name: String, safari: Bool = false) {
        self.id = id
        self.name = name
        self.safari = safari
    }

    static let supported = [
        Browser("com.apple.Safari", "Safari", safari: true),
        Browser("com.apple.SafariTechnologyPreview", "Safari Preview", safari: true),
        Browser("com.google.Chrome", "Chrome"),
        Browser("com.brave.Browser", "Brave"),
        Browser("com.microsoft.edgemac", "Edge"),
        Browser("company.thebrowser.Browser", "Arc"),
        Browser("com.vivaldi.Vivaldi", "Vivaldi"),
        Browser("com.google.Chrome.canary", "Chrome Canary"),
    ]

    @MainActor static var running: [Browser] {
        let bundleIDs = Set(NSWorkspace.shared.runningApplications.compactMap(\.bundleIdentifier))
        return supported.filter { bundleIDs.contains($0.id) }
    }

    static func preferred(in running: [Browser], frontmost: String?, previous: Browser?) -> Browser? {
        running.first { $0.id == frontmost } ?? running.first { $0 == previous } ?? running.first
    }

    enum TabError: LocalizedError, Equatable {
        case permission(String), noPage(String), unavailable(String)
        var errorDescription: String? {
            switch self {
            case .permission(let browser):
                "Allow Pocket Bar to read \(browser) in Privacy & Security → Automation, or paste the link."
            case .noPage(let browser):
                "Open a web page in \(browser), or paste its link."
            case .unavailable(let browser):
                "Couldn’t read the \(browser) tab. Copy its link and paste it here."
            }
        }
    }

    // Only fixed browser IDs and scripting terms enter the script.
    var script: String {
        let tab = safari ? "current tab" : "active tab"
        return """
        if not (application id "\(id)" is running) then return ""
        with timeout of 8 seconds
            try
                tell application id "\(id)"
                    if (count of windows) is 0 then return ""
                    set selectedAddress to URL of \(tab) of front window
                end tell
                if selectedAddress is missing value then return ""
                return selectedAddress
            on error number errNumber
                return "pocket-error:" & errNumber
            end try
        end timeout
        """
    }

    func parse(_ data: Data) throws -> String {
        guard data.count <= 65_536, let text = String(data: data, encoding: .utf8) else { throw TabError.unavailable(name) }
        let address = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if address == "pocket-error:-1743" { throw TabError.permission(name) }
        if address.hasPrefix("pocket-error:") { throw TabError.unavailable(name) }
        guard let url = try? Downloader.validatedURL(address) else { throw TabError.noPage(name) }
        return url.absoluteString
    }

    func address() async throws -> String {
        let request = PocketEngine.Command(executable: URL(fileURLWithPath: "/usr/bin/osascript"),
                                           arguments: ["-e", script], timeout: 20, limit: 65_536)
        let data: Data
        do { data = try await request.run() }
        catch is CancellationError { throw CancellationError() }
        catch { throw TabError.unavailable(name) }
        return try parse(data)
    }
}
