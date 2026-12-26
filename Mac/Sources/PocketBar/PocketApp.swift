import AppKit
import SwiftUI
import PocketEngine

@main
enum PocketApp {
    @MainActor static func main() {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        // Finder normally reopens the existing process. A direct invocation of
        // the bundled executable must not create a second status item either.
        if let bundle = Bundle.main.bundleIdentifier,
           let existing = NSRunningApplication.runningApplications(withBundleIdentifier: bundle)
            .first(where: { $0.processIdentifier != ProcessInfo.processInfo.processIdentifier && !$0.isTerminated }) {
            existing.activate()
            return
        }
        let delegate = PocketDelegate()
        app.delegate = delegate
        withExtendedLifetime(delegate) { app.run() }
    }
}

@MainActor
final class PocketDelegate: NSObject, NSApplicationDelegate, NSPopoverDelegate {
    let model = PanelModel()
    private let popover = NSPopover()
    private var statusItem: NSStatusItem?
    private var lastProgress: Int?
    private var wasBusy = false
    private var quitting = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        let status = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        statusItem = status
        status.button?.target = self
        status.button?.action = #selector(toggle)
        status.button?.sendAction(on: [.leftMouseUp, .rightMouseUp])
        status.button?.imagePosition = .imageOnly
        status.button?.setAccessibilityLabel("Pocket Bar downloads")
        popover.behavior = .transient
        popover.animates = !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion
        popover.delegate = self
        let host = NSHostingController(rootView: PocketPanel(model: model))
        host.sizingOptions = [.preferredContentSize]
        popover.contentViewController = host
        model.requestClose = { [weak self] in self?.popover.performClose(nil) }
        model.chooseFolder = { [weak self] in self?.selectDestination() }
        model.queue.didChange = { [weak self] in self?.refreshStatus() }
        _ = AppUpdates.shared
        installMenus()
        refreshStatus()
        #if DEBUG
        if CommandLine.arguments.contains("--show-pocket") { present() }
        #endif
    }

    private func installMenus() {
        let bar = NSMenu()
        let app = NSMenu(title: "Pocket Bar")
        let applicationItem = NSMenuItem()
        bar.addItem(applicationItem)
        applicationItem.submenu = app
        for (title, selector, key) in [
            ("New Download", #selector(newDownload), "n"),
            ("Enter Link", #selector(enterLink), "l"),
            ("Downloads", #selector(transfers), "d"),
            ("Settings…", #selector(settings), ","),
            ("Check for Updates…", #selector(checkUpdates), ""),
            ("Close", #selector(closePanel), "w"),
            ("Quit Pocket Bar", #selector(quit), "q")
        ] {
            if selector == #selector(checkUpdates), !AppUpdates.shared.available { continue }
            let command = app.addItem(withTitle: title, action: selector, keyEquivalent: key)
            command.target = self
        }
        let item = NSMenuItem()
        bar.addItem(item)
        let edit = NSMenu(title: "Edit")
        for (title, action, key) in [
            ("Undo", Selector(("undo:")), "z"), ("Cut", #selector(NSText.cut(_:)), "x"),
            ("Copy", #selector(NSText.copy(_:)), "c"), ("Paste", #selector(NSText.paste(_:)), "v"),
            ("Select All", #selector(NSText.selectAll(_:)), "a")
        ] {
            let command = edit.addItem(withTitle: title, action: action, keyEquivalent: key)
            if key == "v" {
                command.action = #selector(pasteFromMenu(_:))
                command.target = self
            }
        }
        item.submenu = edit
        NSApplication.shared.mainMenu = bar
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        present()
        return false
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    @objc private func toggle() {
        if NSApp.currentEvent?.type == .rightMouseUp {
            let menu = NSMenu()
            for (title, action) in [
                ("Paste link", #selector(paste)), ("Downloads", #selector(transfers)),
                ("Open folder", #selector(openFolder)), ("Settings…", #selector(settings)),
                ("Check for Updates…", #selector(checkUpdates)), ("Quit Pocket Bar", #selector(quit))
            ] {
                if action == #selector(checkUpdates), !AppUpdates.shared.available { continue }
                if action == #selector(quit) { menu.addItem(.separator()) }
                let item = menu.addItem(withTitle: title, action: action, keyEquivalent: "")
                item.target = self
                if action == #selector(checkUpdates) { item.toolTip = AppUpdates.shared.history }
            }
            statusItem?.menu = menu
            statusItem?.button?.performClick(nil)
            statusItem?.menu = nil
        } else if NSApp.currentEvent?.modifierFlags.contains(.option) == true {
            paste()
        } else if popover.isShown { popover.performClose(nil) }
        else { present() }
    }

    @objc private func paste() { present(); model.paste() }
    @objc private func pasteFromMenu(_ sender: Any?) {
        if let editor = NSApp.keyWindow?.firstResponder as? NSTextView, editor.isEditable {
            editor.paste(sender)
        } else if popover.isShown {
            model.paste()
        }
    }
    @objc private func newDownload() { model.home(resetInput: true); present() }
    @objc private func enterLink() { model.home(); present(); model.focusRequest += 1 }
    @objc private func closePanel() { popover.performClose(nil) }
    @objc private func transfers() { model.go(to: .transfers); present() }
    @objc private func settings() { model.go(to: .preferences); present() }
    @objc private func checkUpdates() {
        popover.performClose(nil)
        AppUpdates.shared.check()
    }
    @objc private func openFolder() {
        if FolderAccess.permits(model.folder) { NSWorkspace.shared.open(model.folder) }
    }
    @objc private func quit() { NSApp.terminate(nil) }

    private func present() {
        guard let button = statusItem?.button else { return }
        model.updateBrowsers()
        NSApp.activate()
        if !popover.isShown {
            popover.animates = !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        }
        popover.contentViewController?.view.window?.makeKey()
        statusItem?.button?.highlight(true)
    }

    func popoverDidClose(_ notification: Notification) { statusItem?.button?.highlight(false) }

    private func selectDestination() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.allowsMultipleSelection = false
        if FolderAccess.permits(model.folder) { panel.directoryURL = model.folder }
        panel.prompt = "Choose folder"
        popover.behavior = .applicationDefined
        panel.begin { [weak self] answer in
            guard let self else { return }
            self.popover.behavior = .transient
            if answer == .OK, let url = panel.url {
                if FolderAccess.permits(url) { self.model.folder = url }
                else { self.model.error = "This folder is excluded. Choose another save location." }
            }
            self.present()
        }
    }

    private func refreshStatus() {
        let running = model.queue.running
        var progress: Int?
        if case .transferring(let value) = running?.phase, let fraction = value.fraction {
            progress = min(100, max(0, Int(fraction * 100)))
        }
        let busy = running != nil
        let button = statusItem?.button
        button?.toolTip = running.map { item in
            (progress.map { "\($0)% · " } ?? "") + item.item.title
        } ?? "Pocket Bar · Option-click to paste"
        guard button?.image == nil || progress != lastProgress || busy != wasBusy else { return }
        lastProgress = progress
        wasBusy = busy
        button?.image = Self.glyph(busy: busy, percent: progress)
    }

    static func glyph(busy: Bool, percent: Int?) -> NSImage {
        let image = NSImage(size: NSSize(width: 20, height: 20), flipped: false) { _ in
            NSColor.black.setStroke()
            let arrow = NSBezierPath()
            arrow.lineCapStyle = .round
            arrow.lineJoinStyle = .round
            arrow.lineWidth = 1.85
            arrow.move(to: .init(x: 10, y: 16.8))
            arrow.line(to: .init(x: 10, y: 8))
            arrow.move(to: .init(x: 6.2, y: 11))
            arrow.line(to: .init(x: 10, y: 7.3))
            arrow.line(to: .init(x: 13.8, y: 11))
            arrow.stroke()
            let tray = NSBezierPath()
            tray.lineCapStyle = .round
            tray.lineJoinStyle = .round
            tray.lineWidth = 1.8
            if busy {
                NSColor.black.withAlphaComponent(0.28).setStroke()
                tray.appendArc(withCenter: .init(x: 10, y: 10), radius: 8.7, startAngle: 0, endAngle: 360)
                tray.stroke()
                tray.removeAllPoints()
                NSColor.black.setStroke()
                if let percent, percent > 0 {
                    tray.appendArc(withCenter: .init(x: 10, y: 10), radius: 8.7,
                                   startAngle: 90, endAngle: 90 - CGFloat(percent) * 3.6, clockwise: true)
                } else if percent == nil {
                    tray.setLineDash([1, 3], count: 2, phase: 0)
                    tray.appendArc(withCenter: .init(x: 10, y: 10), radius: 8.7, startAngle: 0, endAngle: 360)
                }
            } else {
                tray.move(to: .init(x: 2.5, y: 3.4))
                tray.curve(to: .init(x: 17.5, y: 3.4),
                           controlPoint1: .init(x: 7, y: 5.1), controlPoint2: .init(x: 13, y: 5.1))
                tray.move(to: .init(x: 10, y: 4.65))
                tray.line(to: .init(x: 10, y: 2.3))
            }
            tray.stroke()
            return true
        }
        image.isTemplate = true
        return image
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard !quitting else { return .terminateLater }
        if model.queue.pendingCount > 0 {
            let alert = NSAlert()
            alert.messageText = "Quit and stop downloads?"
            alert.informativeText = "Unfinished transfers will be cancelled. Your saved files will stay in place."
            alert.addButton(withTitle: "Keep downloading")
            alert.addButton(withTitle: "Stop and quit")
            guard alert.runModal() == .alertSecondButtonReturn else { return .terminateCancel }
        } else if model.page != .inspecting && model.page != .resolving {
            return .terminateNow
        }
        quitting = true
        Task {
            await model.prepareToQuit()
            sender.reply(toApplicationShouldTerminate: true)
        }
        return .terminateLater
    }
}
