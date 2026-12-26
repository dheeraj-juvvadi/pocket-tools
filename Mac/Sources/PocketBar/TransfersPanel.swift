import AppKit
import PocketEngine
import SwiftUI

struct TransferSummary: View {
    let job: Transfer
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    private var p: Palette { Palette(scheme) }

    private var percentage: String? {
        guard case .transferring(let value) = job.phase, let fraction = value.fraction,
              fraction.isFinite else { return nil }
        return "\(Int(max(0, min(1, fraction)) * 100))%"
    }
    private var status: String {
        switch job.phase {
        case .queued: return "Queued"
        case .preparing: return "Preparing…"
        case .cancelling: return "Stopping…"
        case .failed(let message): return message
        case .transferring(let value):
            if value.stage == .processing { return "Finishing file…" }
            var parts: [String] = []
            if percentage == nil, let bytes = value.downloadedBytes { parts.append(Display.bytes(bytes)) }
            if let speed = value.bytesPerSecond, speed > 0, speed < 1e15 { parts.append("\(Display.bytes(Int64(speed)))/s") }
            if let eta = value.eta, eta > 0, eta < 31_536_000 { parts.append("\(Display.time(eta)) left") }
            return parts.isEmpty ? "Downloading…" : parts.joined(separator: " · ")
        }
    }
    var body: some View {
        HStack(spacing: 11) {
            Poster(item: job.item, width: job.phase.pending ? 78 : 66)
            VStack(alignment: .leading, spacing: 5) {
                HStack(spacing: 5) {
                    Text(job.item.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                    Spacer(minLength: 0)
                    if let percentage {
                        Text(percentage).font(.system(size: 12, weight: .semibold)).monospacedDigit().fixedSize()
                    }
                }
                HStack(spacing: 6) {
                    if job.phase.pending {
                        Text(job.selected?.label ?? job.request.label).foregroundStyle(p.active).fixedSize()
                    }
                    Text(status).lineLimit(job.phase.pending ? 1 : 4).foregroundStyle(p.muted)
                        .fixedSize(horizontal: false, vertical: true)
                }.font(.system(size: 11, weight: .medium)).monospacedDigit()
                if case .transferring(let value) = job.phase {
                    if let progress = value.fraction {
                        GeometryReader { geometry in
                            Capsule().fill(p.key).overlay(alignment: .leading) {
                                Capsule().fill(p.active)
                                    .frame(width: geometry.size.width * min(1, max(0, progress)))
                                    .animation(reduced ? nil : .linear(duration: 0.12), value: progress)
                            }
                        }.frame(height: 3)
                    } else if !reduced {
                        ProgressView().progressViewStyle(.linear).controlSize(.small)
                    }
                }
            }
        }
        .accessibilityElement(children: .combine)
        .help(job.item.title + "\n" + status)
    }
}

struct SavedRow: View {
    let queue: TransferQueue
    let file: SavedFile
    @Environment(\.colorScheme) private var scheme
    @State private var missing = false
    @State private var hovered = false
    @State private var sift: URL?
    @State private var handoffFailed = false
    private var p: Palette { Palette(scheme) }
    private var details: String {
        if missing { return "Moved or removed" }
        return [file.quality, file.url.pathExtension.uppercased(), file.savedAt.formatted(.relative(presentation: .numeric))]
            .filter { !$0.isEmpty }.joined(separator: " · ")
    }

    var body: some View {
        HStack(spacing: 7) {
            Button(action: open) {
                HStack(spacing: 11) {
                    Image(systemName: missing ? "questionmark.folder" : (hovered ? "play.circle" : "checkmark.circle"))
                        .font(.system(size: 19)).foregroundStyle(missing ? p.muted : p.active)
                        .frame(width: 24)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(file.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                        Text(details).font(.system(size: 11.5)).foregroundStyle(p.muted).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }.contentShape(Rectangle())
            }
            .buttonStyle(.plain).help(file.url.lastPathComponent)
            .accessibilityLabel("Open \(file.title)").accessibilityValue(details)
            .onHover { hovered = $0 }
            if missing {
                IconKey("xmark", "Remove from history") { queue.forget(file.id) }
            } else {
                if let sift {
                    IconKey("text.magnifyingglass", "Find in Sift") { find(in: sift) }
                }
                IconKey("folder", "Reveal in Finder", action: reveal)
            }
        }
        .frame(height: 44)
        .onAppear { if SiftHandoff.supports(file.url) { sift = SiftHandoff.installedApplication() } }
        .alert("Couldn’t open this video in Sift", isPresented: $handoffFailed) {
            Button("Show in Finder", action: reveal)
            Button("OK", role: .cancel) {}
        } message: { Text("Check that Sift is installed and the video is still available.") }
        .contextMenu {
            Button("Open", action: open)
            if let sift { Button("Find in Sift") { find(in: sift) } }
            Button("Show in Finder", action: reveal)
            Button("Copy file") {
                guard file.exists else { missing = true; return }
                NSPasteboard.general.clearContents()
                NSPasteboard.general.writeObjects([file.url as NSURL])
            }
            Divider()
            Button("Remove from history") { queue.forget(file.id) }
        }
    }

    private func find(in app: URL) {
        guard file.exists else { missing = true; return }
        Task {
            do { try await SiftHandoff.send(file.url, to: app) }
            catch { handoffFailed = true }
        }
    }

    private func open() {
        guard file.exists else { missing = true; return }
        missing = false
        NSWorkspace.shared.open(file.url)
    }
    private func reveal() {
        guard file.exists else { missing = true; return }
        missing = false
        NSWorkspace.shared.activateFileViewerSelecting([file.url])
    }
}

struct TransfersPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    private var p: Palette { Palette(scheme) }
    private var queue: TransferQueue { model.queue }
    private var empty: Bool { queue.history.isEmpty && queue.jobs.isEmpty }
    private var listHeight: CGFloat {
        let jobs = queue.jobs.reduce(0) { $0 + ($1.phase.pending ? 66 : 96) }
        return min(365, CGFloat(jobs + queue.history.count * 52 + (queue.history.isEmpty ? 0 : 24)))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if empty {
                HStack(spacing: 12) {
                    Image(systemName: "tray").font(.system(size: 23, weight: .regular)).foregroundStyle(p.muted)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("No downloads yet").font(.system(size: 14, weight: .semibold))
                        Text("Saved video and audio will appear here.").font(.system(size: 12)).foregroundStyle(p.muted)
                    }
                }.padding(.vertical, 12)
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(queue.jobs) { job in
                            HStack(spacing: 4) {
                                TransferSummary(job: job)
                                if !job.phase.pending {
                                    IconKey("arrow.clockwise", "Retry in selected folder") {
                                        queue.retry(job.id, folder: model.folder)
                                    }
                                }
                                IconKey("xmark", job.phase.pending ? "Cancel download" : "Dismiss") {
                                    queue.cancel(job.id)
                                }.disabled(job.phase == .cancelling)
                            }
                            .frame(minHeight: job.phase.pending ? 66 : 96)
                            .contextMenu {
                                if !job.phase.pending {
                                    Button("Retry in selected folder") { queue.retry(job.id, folder: model.folder) }
                                    Button("Check link again") { model.inspect(job.item.url.absoluteString) }
                                }
                                Button(job.phase.pending ? "Cancel download" : "Dismiss") { queue.cancel(job.id) }
                            }
                        }
                        if !queue.history.isEmpty {
                            Text("Saved").font(.system(size: 12, weight: .medium))
                                .foregroundStyle(p.muted).frame(height: 24)
                            ForEach(queue.history) { file in
                                SavedRow(queue: queue, file: file).frame(height: 52)
                            }
                        }
                    }.padding(.trailing, 2)
                }.frame(height: listHeight)
            }
            Hairline()
            HStack(spacing: 10) {
                FolderButton(model: model)
                Spacer(minLength: 0)
                Button { model.home(resetInput: true) } label: {
                    Label("New download", systemImage: "plus")
                }.buttonStyle(KeyStyle(primary: empty, height: 36)).fixedSize()
            }
        }
    }
}
