import AppKit
import Observation
import Sparkle

/// Release builds supply the feed URL and public verification key at packaging time.
/// Local builds and test hosts without a configured channel never contact a feed.
@MainActor @Observable
final class AppUpdates {
    static let shared = AppUpdates()
    private let controller: SPUStandardUpdaterController?
    @ObservationIgnored private var observation: NSKeyValueObservation?
    private(set) var ready = false
    private(set) var automatic = false
    private(set) var lastChecked: Date?
    var history: String {
        guard let lastChecked else { return "No update check yet" }
        return "Last checked " + lastChecked.formatted(date:.abbreviated,time:.shortened)
    }
    let version = Bundle.main.object(forInfoDictionaryKey:"CFBundleShortVersionString") as? String ?? ""
    var available: Bool { controller != nil }

    private init() {
        guard let info = Bundle.main.infoDictionary,
              let feed = info["SUFeedURL"] as? String, URL(string:feed)?.scheme == "https",
              let key = info["SUPublicEDKey"] as? String, Data(base64Encoded:key)?.count == 32,
              info["SURequireSignedFeed"] as? Bool == true,
              info["SUVerifyUpdateBeforeExtraction"] as? Bool == true else {
            controller = nil
            return
        }
        let owner = SPUStandardUpdaterController(startingUpdater:true, updaterDelegate:nil, userDriverDelegate:nil)
        controller = owner
        let updater = owner.updater
        automatic = updater.automaticallyChecksForUpdates
        ready = updater.canCheckForUpdates
        lastChecked = updater.lastUpdateCheckDate
        observation = updater.observe(\.canCheckForUpdates,options:[.new]) { [weak self] _,_ in
            Task { @MainActor in
                self?.ready = self?.controller?.updater.canCheckForUpdates ?? false
                self?.lastChecked = self?.controller?.updater.lastUpdateCheckDate
            }
        }
    }

    func setAutomatic(_ value: Bool) {
        controller?.updater.automaticallyChecksForUpdates = value
        automatic = controller?.updater.automaticallyChecksForUpdates ?? false
    }

    func check() {
        guard let controller, controller.updater.canCheckForUpdates else { return }
        NSApp.activate()
        controller.checkForUpdates(nil)
    }
}
