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
    @Environment(\.accessibilityReduceMotion) private var reduced
    @State private var dropping = false
    @State private var askClear = false
    @FocusState private var linkFocused: Bool
    private var p: Palette { Palette(scheme) }
    private var queue: TransferQueue { model.queue }
    private var title: String {
        switch model.page {
        case .home: "Pocket"
        case .inspecting: "Checking link"
        case .collection: "\(model.collection?.items.count ?? 0) videos"
        case .resolving: "Checking formats"
        case .quality: "Save media"
        case .transfers: "Downloads"
        case .preferences: "Settings"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            if let error = model.error {
                HStack(alignment: .center, spacing: 8) {
                    Image(systemName: "exclamationmark.circle").foregroundStyle(p.active)
                    Text(error).font(.system(size: 12, weight: .medium)).fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    IconKey("xmark", "Dismiss") { model.error = nil }
                }.padding(.bottom, 12)
            }
            Group {
                switch model.page {
                case .home: home
                case .inspecting, .resolving: reading
                case .collection: CollectionPanel(model: model)
                case .quality: FormatPanel(model: model)
                case .transfers: TransfersPanel(model: model)
                case .preferences: settings
                }
            }
            .id(model.page)
            .transition(reduced ? .identity : .opacity)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 18)
        .padding(.bottom, 17)
        .foregroundStyle(p.ink)
        .tint(p.active)
        .background(p.paper)
        .overlay {
            if dropping {
                RoundedRectangle(cornerRadius: 19).strokeBorder(p.orange, lineWidth: 2).padding(3)
                    .allowsHitTesting(false)
            }
        }
        .dropDestination(for: String.self) { values, _ in
            guard let first = values.first else { return false }
            model.inspect(first)
            return true
        } isTargeted: { dropping = $0 }
        .dropDestination(for: URL.self) { urls, _ in
            guard let url = urls.first else { return false }
            model.inspect(url.absoluteString)
            return true
        } isTargeted: { dropping = $0 }
        .onExitCommand { model.back() }
        .onChange(of: model.page) { _, _ in linkFocused = false }
        .alert("Clear saved history?", isPresented: $askClear) {
            Button("Clear history", role: .destructive) { queue.clearHistory() }
            Button("Cancel", role: .cancel) {}
        } message: { Text("Files on your Mac will stay where they are.") }
    }

    private var header: some View {
        HStack(spacing: 6) {
            if model.page != .home {
                IconKey("chevron.backward", "Back") { model.back() }.padding(.leading, -7)
            } else {
                PocketGlyph().fill(p.orange).frame(width: 20, height: 21)
            }
            Text(title).font(.system(size: model.page == .home ? 20 : 17, weight: .semibold))
                .tracking(-0.55).lineLimit(1)
            Spacer()
            if model.page != .transfers {
                IconKey("arrow.down.circle", "Downloads") { model.go(to: .transfers) }
                    .overlay(alignment: .topTrailing) {
                        if queue.pendingCount > 0 {
                            Circle().fill(p.orange).frame(width: 7, height: 7).overlay(Circle().stroke(p.paper, lineWidth: 1.5))
                        }
                    }
            }
            if model.page != .preferences {
                IconKey("gearshape", "Settings") { model.go(to: .preferences) }
            } else {
                IconKey("power", "Quit Pocket") { NSApplication.shared.terminate(nil) }
            }
        }
        .padding(.top, 13).padding(.bottom, 15).padding(.trailing, -5)
    }

    private var home: some View {
        VStack(alignment: .leading, spacing: 13) {
            HStack(spacing: 8) {
                Image(systemName: "link").font(.system(size: 14, weight: .medium)).foregroundStyle(p.muted)
                TextField("Paste or drop a video link", text: $model.input)
                    .textFieldStyle(.plain).font(.system(size: 14))
                    .focused($linkFocused)
                    .onChange(of: model.input) { _, _ in model.error = nil }
                    .onSubmit { model.inspect(model.input) }
                if !model.input.isEmpty {
                    IconKey("xmark.circle.fill", "Clear link") { model.input = ""; linkFocused = true }
                }
            }
            .padding(.leading, 13).padding(.trailing, 8)
            .frame(height: 45).background(p.key, in: RoundedRectangle(cornerRadius: 13))
            .overlay(RoundedRectangle(cornerRadius: 13).stroke(linkFocused ? p.active.opacity(0.8) : .clear))
            .accessibilityElement(children: .contain)
            HStack(spacing: 9) {
                Button {
                    if model.input.isEmpty { model.paste() } else { model.inspect(model.input) }
                } label: {
                    Label(model.input.isEmpty ? "Paste link" : "Find videos",
                          systemImage: model.input.isEmpty ? "doc.on.clipboard" : "arrow.right")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(KeyStyle(primary: true, height: 42))
                .keyboardShortcut(.return, modifiers: [])
                if let browser = model.lastBrowser {
                    Button { model.browserLink() } label: {
                        Label("\(browser.name) tab", systemImage: "macwindow")
                    }
                    .buttonStyle(KeyStyle(height: 42))
                    .help("Read the current tab’s address in \(browser.name)")
                }
            }
            if !model.engine.hasYTDLP {
                Text("Install yt-dlp to check links. Setup is in Settings.").font(.callout).foregroundStyle(p.muted)
            }
            if !queue.jobs.isEmpty || !queue.history.isEmpty {
                Divider().opacity(0.7).padding(.top, 1)
                if let job = queue.running ?? queue.jobs.first {
                    Button { model.go(to: .transfers) } label: {
                        TransferSummary(job: job).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                } else if let file = queue.history.first {
                    SavedRow(queue: queue, file: file)
                }
            }
            FolderButton(model: model).padding(.top, 1)
        }
    }

    private var reading: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 13) {
                ProgressView().controlSize(.small)
                VStack(alignment: .leading, spacing: 3) {
                    Text(model.current?.title ?? URL(string: model.input)?.host ?? "Browser tab")
                        .font(.system(size: 14, weight: .semibold)).lineLimit(2)
                    Text(model.page == .resolving ? "Reading quality and size…" : "Looking for videos…")
                        .font(.system(size: 12)).foregroundStyle(p.muted)
                }
                Spacer()
                Button("Cancel") { model.back() }.buttonStyle(KeyStyle(height: 32))
            }
            .padding(.vertical, 12)
            Divider()
            FolderButton(model: model)
        }
    }

    private var settings: some View {
        VStack(alignment: .leading, spacing: 16) {
            Picker("Appearance", selection: $model.appearance) {
                ForEach(PocketAppearance.allCases, id: \.self) { Text($0.rawValue).tag($0) }
            }.pickerStyle(.segmented)
            HStack {
                Text("Default quality")
                Spacer()
                Picker("", selection: $model.preferred) {
                    ForEach(PreferredQuality.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                }.labelsHidden().fixedSize()
            }
            Toggle("Reveal finished files in Finder", isOn: $model.revealOnFinish)
                .toggleStyle(.switch).controlSize(.small)
                .frame(maxWidth: .infinity, alignment: .leading)
            FolderButton(model: model)
            Divider()
            HStack(spacing: 18) {
                DependencyBadge(name: "yt-dlp", ready: model.engine.hasYTDLP)
                DependencyBadge(name: "FFmpeg", ready: model.engine.hasFFmpeg)
            }
            if !model.engine.hasYTDLP || !model.engine.hasFFmpeg {
                Text("In Terminal, run this Homebrew command, then reopen Pocket.")
                    .font(.caption).foregroundStyle(p.muted)
                Text("brew install yt-dlp ffmpeg").font(.system(.callout, design: .monospaced)).textSelection(.enabled)
            }
            Text("Option-click the menu bar icon to paste a link. Pocket reads your clipboard only when you paste.")
                .font(.system(size: 12)).foregroundStyle(p.muted).fixedSize(horizontal: false, vertical: true)
            HStack {
                Button("Clear history") { askClear = true }.disabled(queue.history.isEmpty)
                Spacer()
                Button("Quit Pocket") { NSApplication.shared.terminate(nil) }.keyboardShortcut("q")
            }.buttonStyle(KeyStyle(height: 33))
        }
        .font(.system(size: 13, weight: .medium))
    }
}

struct PocketGlyph: Shape {
    func path(in r: CGRect) -> Path {
        var path = Path()
        func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint { .init(x: x * r.width, y: y * r.height) }
        path.move(to: pt(0,0.21))
        path.addQuadCurve(to: pt(0.17,0.06), control: pt(0,0.06))
        path.addLine(to: pt(0.83,0.06))
        path.addQuadCurve(to: pt(1,0.21), control: pt(1,0.06))
        path.addLine(to: pt(1,0.59))
        path.addQuadCurve(to: pt(0.85,0.79), control: pt(1,0.71))
        path.addLine(to: pt(0.57,0.94))
        path.addQuadCurve(to: pt(0.43,0.94), control: pt(0.5,0.98))
        path.addLine(to: pt(0.15,0.79))
        path.addQuadCurve(to: pt(0,0.59), control: pt(0,0.71))
        path.closeSubpath()
        path.move(to: pt(0.19,0.38))
        path.addLine(to: pt(0.5,0.66))
        path.addLine(to: pt(0.81,0.38))
        path.addLine(to: pt(0.73,0.29))
        path.addLine(to: pt(0.5,0.49))
        path.addLine(to: pt(0.27,0.29))
        path.closeSubpath()
        return path
    }
}

private struct DependencyBadge: View {
    let name: String
    let ready: Bool
    var body: some View {
        Label(name, systemImage: ready ? "checkmark.circle.fill" : "exclamationmark.triangle")
            .foregroundStyle(ready ? .primary : .secondary).accessibilityValue(ready ? "Installed" : "Missing")
    }
}

struct FolderButton: View {
    let model: PanelModel
    @Environment(\.colorScheme) private var scheme
    var body: some View {
        HStack(spacing: 5) {
            Button { NSWorkspace.shared.open(model.folder) } label: {
                Label(model.folder.lastPathComponent, systemImage: "folder")
                    .lineLimit(1).truncationMode(.middle)
            }
            .help(model.folder.path)
            Spacer()
            Button("Change…") { model.chooseFolder?() }.help("Choose download folder")
        }
        .foregroundStyle(Palette(scheme).muted)
        .font(.system(size: 12, weight: .medium))
        .buttonStyle(.plain)
    }
}
