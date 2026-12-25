import AppKit
import Foundation

/// Only read the selected browser's current tab URL, in response to the Tab button.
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
        Browser("com.google.Chrome", "Chrome"),
        Browser("com.brave.Browser", "Brave"),
        Browser("com.microsoft.edgemac", "Edge"),
        Browser("company.thebrowser.Browser", "Arc"),
        Browser("com.vivaldi.Vivaldi", "Vivaldi"),
        Browser("com.google.Chrome.canary", "Chrome Canary"),
    ]

    @MainActor static func recent(previous: Browser?) -> Browser? {
        let apps = NSWorkspace.shared.runningApplications
        let active = NSWorkspace.shared.frontmostApplication?.bundleIdentifier
        let running = supported.filter { browser in apps.contains { $0.bundleIdentifier == browser.id } }
        return running.first { $0.id == active } ?? running.first { $0 == previous } ?? running.first
    }

    func address() async -> String? {
        // Browser IDs are fixed constants. Neither page content nor user text enters this script.
        let tab = safari ? "current tab" : "active tab"
        let script = """
        with timeout of 6 seconds
            tell application id "\(id)"
                if (count of windows) > 0 then return URL of \(tab) of front window
            end tell
        end timeout
        """
        return await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let process = Process()
                let pipe = Pipe()
                process.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
                process.arguments = ["-e", script]
                process.standardOutput = pipe
                process.standardInput = FileHandle.nullDevice
                process.standardError = FileHandle.nullDevice
                do {
                    try process.run()
                    let output = pipe.fileHandleForReading.readDataToEndOfFile()
                    process.waitUntilExit()
                    let result = process.terminationStatus == 0 && output.count <= 65_536
                        ? String(data: output, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
                        : nil
                    continuation.resume(returning: result)
                } catch {
                    continuation.resume(returning: nil)
                }
            }
        }
    }
}
