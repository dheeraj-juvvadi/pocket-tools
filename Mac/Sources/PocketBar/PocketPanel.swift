import AppKit
import SwiftUI
import PocketEngine

struct PocketPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var system

    var body: some View {
        let scheme: ColorScheme = switch model.appearance {
        case .dark: .dark
        case .light: .light
        case .system: system
        }
        PanelContent(model: model)
            .environment(\.colorScheme, scheme)
            .preferredColorScheme(model.appearance == .system ? nil : scheme)
            .frame(width: 396)
            .fixedSize(horizontal: false, vertical: true)
    }
}

private struct PanelContent: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @State private var dropping = false
    @FocusState private var linkFocused: Bool
    private var p: Palette { Palette(scheme) }
    private var queue: TransferQueue { model.queue }
    private var title: String {
        switch model.page {
        case .home: "Pocket Bar"
        case .inspecting: "Checking link"
        case .collection: model.collection?.items.count == 1 ? "1 video" : "\(model.collection?.items.count ?? 0) videos"
        case .resolving: "Checking formats"
        case .quality: "Save media"
        case .transfers: "Downloads"
        case .preferences: "Settings"
        }
    }

    var body: some View {
        Group {
            if model.page == .quality {
                FormatPanel(model: model)
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    header
                    if let error = model.error {
                        HStack(alignment: .center, spacing: 8) {
                            Image(systemName: "exclamationmark.circle").foregroundStyle(p.active)
                            Text(error).font(.system(size: 12, weight: .medium)).fixedSize(horizontal: false, vertical: true)
                            Spacer(minLength: 0)
                            IconKey("xmark", "Dismiss message") { model.error = nil }
                        }
                        .padding(.bottom, 12)
                        .accessibilityElement(children: .contain)
                    }
                    Group {
                        switch model.page {
                        case .home: home
                        case .inspecting, .resolving: reading
                        case .collection: CollectionPanel(model: model)
                        case .transfers: TransfersPanel(model: model)
                        case .preferences: PreferencesPanel(model: model)
                        case .quality: EmptyView()
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.horizontal, 18)
                .padding(.bottom, 14)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .foregroundStyle(p.ink)
        .tint(p.active)
        .background(p.paper)
        .overlay {
            if dropping {
                RoundedRectangle(cornerRadius: 19).strokeBorder(p.active, lineWidth: 2).padding(3)
                    .allowsHitTesting(false)
            }
        }
        .dropDestination(for: String.self) { values, _ in
            guard !values.isEmpty else { return false }
            model.inspect(values.joined(separator: "\n"))
            return true
        } isTargeted: { dropping = $0 }
        .dropDestination(for: URL.self) { urls, _ in
            guard !urls.isEmpty else { return false }
            model.inspect(urls.map(\.absoluteString).joined(separator: "\n"))
            return true
        } isTargeted: { dropping = $0 }
        .onExitCommand { model.back() }
        .onChange(of: model.page) { _, _ in linkFocused = false }
        .onChange(of: model.focusRequest) { _, _ in linkFocused = true }
    }

    private var header: some View {
        HStack(spacing: 5) {
            if model.page == .home {
                PocketGlyph().foregroundStyle(p.active).frame(width: 22, height: 22)
            } else {
                IconKey("chevron.backward", "Back") { model.back() }.padding(.leading, -7)
            }
            Text(title)
                .font(.system(size: 18, weight: .semibold)).tracking(-0.55)
                .lineLimit(1).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 4)
            if model.page != .transfers {
                IconKey("arrow.down.circle", "Downloads") { model.go(to: .transfers) }
                    .accessibilityValue(queue.pendingCount > 0 ? "\(queue.pendingCount) in progress" : "")
                    .overlay(alignment: .topTrailing) {
                        if queue.pendingCount > 0 {
                            Circle().fill(p.active).frame(width: 7, height: 7)
                                .overlay(Circle().stroke(p.paper, lineWidth: 1.5)).allowsHitTesting(false)
                        }
                    }
            }
            if model.page != .preferences {
                IconKey("gearshape", "Settings") { model.go(to: .preferences) }
            }
        }
        .padding(.top, 12).padding(.bottom, 12).padding(.trailing, -5)
    }

    private var home: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "link").font(.system(size: 14, weight: .medium)).foregroundStyle(p.muted)
                    .accessibilityHidden(true)
                TextField("Paste or drop video links", text: $model.input)
                    .textFieldStyle(.plain).font(.system(size: 13.5))
                    .focused($linkFocused)
                    .onChange(of: model.input) { _, _ in model.error = nil }
                    .onSubmit { submitLink() }
                    .accessibilityLabel("Video link")
                if !model.input.isEmpty {
                    IconKey("xmark.circle.fill", "Clear link") { model.input = ""; linkFocused = true }
                }
                Button(action: submitLink) {
                    HStack(spacing: 6) {
                        if model.input.isEmpty {
                            Image(systemName: "doc.on.clipboard").font(.system(size: 12, weight: .medium))
                            Text("Paste")
                        } else {
                            Text("Find")
                            Image(systemName: "arrow.right").font(.system(size: 11, weight: .semibold))
                        }
                    }
                }
                .buttonStyle(KeyStyle(primary: true, height: 34, radius: 10, padding: 12))
                .keyboardShortcut(.return, modifiers: [])
                .accessibilityLabel(model.input.isEmpty ? "Paste and check video link" : "Find videos")
                .layoutPriority(1)
            }
            .padding(.leading, 13).padding(.trailing, 6)
            .frame(height: 46).background(p.key, in: RoundedRectangle(cornerRadius: 15, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 15, style: .continuous)
                .strokeBorder(linkFocused ? p.active.opacity(0.68) : p.hairline, lineWidth: 0.85)
                .allowsHitTesting(false))
            .accessibilityElement(children: .contain)
            if !model.engine.hasYTDLP {
                Button { model.go(to: .preferences) } label: {
                    Label("Set up yt-dlp in Settings", systemImage: "exclamationmark.circle")
                }.buttonStyle(.plain).foregroundStyle(p.active)
            }
            if !queue.jobs.isEmpty || !queue.history.isEmpty {
                if let job = queue.running ?? queue.jobs.first {
                    Button { model.go(to: .transfers) } label: {
                        TransferSummary(job: job).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                } else if let file = queue.history.first {
                    SavedRow(queue: queue, file: file)
                }
                Hairline()
            }
            HStack(spacing: 8) {
                FolderButton(model: model)
                Spacer(minLength: 6)
                if let browser = model.lastBrowser {
                    TabButton(model: model, browser: browser).layoutPriority(1)
                }
            }.frame(minHeight: 25)
        }
    }

    private func submitLink() {
        if model.input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { model.paste() }
        else { model.inspect(model.input) }
    }

    private var reading: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 12) {
                if let item = model.current, item.thumbnail != nil { Poster(item: item, width: 77) }
                else { ProgressView().controlSize(.small).frame(width: 24) }
                VStack(alignment: .leading, spacing: 4) {
                    Text(model.readingLinks > 1 ? "\(model.readingLinks) links" :
                         (model.current?.title ?? URL(string: model.input)?.host ?? model.lastBrowser?.name ?? "Browser tab"))
                        .font(.system(size: 14, weight: .semibold)).lineLimit(2)
                    Text(model.readingLinks > 1 ? "\(model.readCount) checked" :
                         (model.page == .resolving ? "Reading quality and size…" : "Looking for videos…"))
                        .font(.system(size: 12)).foregroundStyle(p.muted)
                }
                Spacer(minLength: 4)
                Button("Cancel") { model.back() }.buttonStyle(KeyStyle(height: 32))
            }.frame(minHeight: 46)
            Hairline()
            FolderButton(model: model)
        }
    }
}

struct Hairline: View {
    @Environment(\.colorScheme) private var scheme
    var body: some View { Rectangle().fill(Palette(scheme).hairline).frame(height: 0.75).accessibilityHidden(true) }
}

struct FolderButton: View {
    let model: PanelModel
    @State private var hover = false
    @Environment(\.colorScheme) private var scheme
    private var name: String { model.folder.lastPathComponent.isEmpty ? "Folder" : model.folder.lastPathComponent }
    var body: some View {
        let p = Palette(scheme)
        Menu {
            Button("Open in Finder") { if FolderAccess.permits(model.folder) { NSWorkspace.shared.open(model.folder) } }
            Button("Choose folder…") { model.chooseFolder?() }
            if let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first,
               model.folder.standardizedFileURL != downloads.standardizedFileURL {
                Divider()
                Button("Use Downloads") { model.folder = downloads }
            }
        } label: {
            HStack(spacing: 7) {
                Image(systemName: "folder").font(.system(size: 14, weight: .regular))
                Text(name).lineLimit(1).truncationMode(.middle)
                Image(systemName: "chevron.down").font(.system(size: 9, weight: .medium)).foregroundStyle(p.muted)
            }
            .font(.system(size: 12.5, weight: .medium))
            .foregroundStyle(hover ? p.active : p.ink.opacity(0.84))
            .frame(minHeight: 25)
            .contentShape(Rectangle())
        }
        .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
        .tint(hover ? p.active : p.ink.opacity(0.84))
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: 165, alignment: .leading)
        .help(model.folder.path).accessibilityLabel("Save location, \(name)")
        .onHover { hover = $0 }
    }
}

private struct TabButton: View {
    let model: PanelModel
    let browser: Browser
    @State private var hover = false
    @Environment(\.colorScheme) private var scheme
    var body: some View {
        let p = Palette(scheme)
        HStack(spacing: 3) {
            Button { model.browserLink() } label: {
                HStack(spacing: 7) {
                    Image(systemName: "macwindow").font(.system(size: 13))
                    Text("Use \(browser.name) tab").lineLimit(1)
                }
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(hover ? p.active : p.ink.opacity(0.84))
                .frame(minHeight: 25).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("Read the active tab’s address in \(browser.name)")
            .onHover { hover = $0 }
            if model.browsers.count > 1 {
                Menu {
                    ForEach(model.browsers) { other in
                        Button("Use \(other.name) tab") { model.lastBrowser = other; model.browserLink() }
                    }
                } label: {
                    Image(systemName: "chevron.down").font(.system(size: 9, weight: .medium))
                        .foregroundStyle(p.muted).frame(width: 17, height: 24)
                }
                .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
                .fixedSize().accessibilityLabel("Choose a browser tab")
            }
        }
    }
}

private struct PreferencesPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @State private var askClear = false
    private var p: Palette { Palette(scheme) }
    private var needsSetup: Bool { !model.engine.hasYTDLP || !model.engine.hasFFmpeg }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            VStack(spacing: 3) {
                preference("Appearance") {
                    Picker("Appearance", selection: $model.appearance) {
                        ForEach(PocketAppearance.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }.labelsHidden().pickerStyle(.segmented).fixedSize()
                }
                preference("Default quality") {
                    Picker("Default quality", selection: $model.preferred) {
                        ForEach(PreferredQuality.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }.labelsHidden().fixedSize()
                }
                preference("Save location") {
                    Button { model.chooseFolder?() } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "folder")
                            Text(model.folder.lastPathComponent).lineLimit(1).truncationMode(.middle)
                            Image(systemName: "chevron.right").font(.system(size: 10))
                        }
                        .frame(maxWidth: 190, alignment: .trailing).contentShape(Rectangle())
                    }.buttonStyle(.plain).foregroundStyle(p.active)
                    .help(model.folder.path).accessibilityLabel("Choose save location")
                }
                preference("Download sound") {
                    Button { model.previewSound() } label: {
                        Image(systemName: "play.circle.fill").font(.system(size: 17))
                            .foregroundStyle(model.completionSound == .quiet ? p.muted.opacity(0.42) : p.active)
                    }.buttonStyle(.plain).disabled(model.completionSound == .quiet)
                        .accessibilityLabel("Preview download sound").help("Preview download sound")
                    Picker("Download sound", selection: $model.completionSound) {
                        ForEach(CompletionSound.allCases, id: \.self) { choice in
                            if choice == .pip { Divider() }
                            Text(choice.rawValue).tag(choice)
                        }
                    }.labelsHidden().frame(width: 112)
                }
                preference("Trackpad feedback") {
                    Toggle("Trackpad feedback", isOn: $model.touchFeedback)
                        .labelsHidden().toggleStyle(.switch).controlSize(.small)
                }
                preference("Reveal in Finder when done") {
                    Toggle("Reveal in Finder when done", isOn: $model.revealOnFinish)
                        .labelsHidden().toggleStyle(.switch).controlSize(.small)
                }
            }
            Hairline()
            HStack(spacing: 18) {
                dependency("yt-dlp", ready: model.engine.hasYTDLP)
                dependency("FFmpeg", ready: model.engine.hasFFmpeg)
            }
            if needsSetup {
                Text("Install the missing tools with Homebrew in Terminal.").foregroundStyle(p.muted)
                Text("brew install yt-dlp ffmpeg").font(.system(size: 12, design: .monospaced)).textSelection(.enabled)
            } else {
                Text("Option-click the menu bar icon to paste a link. Pocket Bar reads your clipboard only when you paste.")
                    .font(.system(size: 12)).foregroundStyle(p.muted).fixedSize(horizontal: false, vertical: true)
            }
            Hairline()
            if AppUpdates.shared.available {
                HStack {
                    Text("v" + AppUpdates.shared.version).foregroundStyle(p.muted).monospacedDigit()
                        .help(AppUpdates.shared.history)
                    Spacer()
                    Toggle("Check daily", isOn: Binding(get:{ AppUpdates.shared.automatic }, set: AppUpdates.shared.setAutomatic))
                        .toggleStyle(.checkbox)
                    Button(AppUpdates.shared.ready ? "Check for updates…" : "Checking…") {
                        model.requestClose?()
                        AppUpdates.shared.check()
                    }.buttonStyle(.plain).foregroundStyle(p.active).disabled(!AppUpdates.shared.ready)
                    .help(AppUpdates.shared.history)
                }.font(.system(size: 12))
                Hairline()
            }
            HStack {
                Button("Clear history…") { askClear = true }.disabled(model.queue.history.isEmpty)
                Spacer()
                Button("Quit Pocket Bar") { NSApplication.shared.terminate(nil) }
            }.buttonStyle(KeyStyle(height: 33))
        }
        .font(.system(size: 13, weight: .medium))
        .alert("Clear saved history?", isPresented: $askClear) {
            Button("Clear history", role: .destructive) { model.queue.clearHistory() }
            Button("Cancel", role: .cancel) {}
        } message: { Text("Files on your Mac will stay where they are.") }
    }

    private func preference(_ label: String, @ViewBuilder content: () -> some View) -> some View {
        HStack(spacing: 7) { Text(label); Spacer(minLength: 5); content() }.frame(minHeight: 32)
    }

    private func dependency(_ name: String, ready: Bool) -> some View {
        Label(name, systemImage: ready ? "checkmark.circle" : "exclamationmark.triangle")
            .font(.system(size: 12, weight: .medium)).foregroundStyle(ready ? p.muted : p.ink)
            .accessibilityValue(ready ? "Installed" : "Missing")
    }
}
