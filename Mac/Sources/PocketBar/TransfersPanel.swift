import AppKit
import PocketEngine
import SwiftUI

struct SavedRow: View {
    let queue: TransferQueue
    let file: SavedFile
    @Environment(\.colorScheme) private var scheme
    @State private var missing = false
    private var p: Palette { Palette(scheme) }
    private var details: String {
        if missing { return "Moved or removed" }
        return [file.quality, file.url.pathExtension.uppercased(), file.savedAt.formatted(.relative(presentation: .numeric))]
            .filter { !$0.isEmpty }.joined(separator: " · ")
    }

    var body: some View {
        HStack(spacing: 7) {
            Button {
                guard file.exists else { missing = true; return }
                NSWorkspace.shared.open(file.url)
            } label: {
                HStack(spacing: 11) {
                    Image(systemName: missing ? "questionmark.folder" : "checkmark.circle.fill")
                        .font(.system(size: 19)).foregroundStyle(missing ? p.muted : p.active)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(file.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                        Text(details).font(.system(size: 11)).foregroundStyle(p.muted).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }.contentShape(Rectangle())
            }
            .buttonStyle(.plain).help(file.url.lastPathComponent)
            if missing {
                IconKey("xmark", "Remove from history") { queue.forget(file.id) }
            } else {
                IconKey("folder", "Reveal in Finder") {
                    guard file.exists else { missing = true; return }
                    NSWorkspace.shared.activateFileViewerSelecting([file.url])
                }
            }
        }
        .frame(height: 44)
        .contextMenu {
            Button("Open") { if file.exists { NSWorkspace.shared.open(file.url) } else { missing = true } }
            Button("Show in Finder") {
                if file.exists { NSWorkspace.shared.activateFileViewerSelecting([file.url]) } else { missing = true }
            }
            Button("Copy file") {
                guard file.exists else { missing = true; return }
                NSPasteboard.general.clearContents()
                NSPasteboard.general.writeObjects([file.url as NSURL])
            }
            Divider()
            Button("Remove from history") { queue.forget(file.id) }
        }
    }
}

struct TransfersPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    private var p: Palette { Palette(scheme) }
    private var queue: TransferQueue { model.queue }
    private var listHeight: CGFloat {
        let jobs = queue.jobs.reduce(0) { $0 + ($1.phase.pending ? 68 : 92) }
        return min(365, CGFloat(jobs + queue.history.count * 56 + (queue.history.isEmpty ? 0 : 28)))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if queue.history.isEmpty && queue.jobs.isEmpty {
                HStack(spacing: 12) {
                    Image(systemName: "tray").font(.system(size: 24)).foregroundStyle(p.muted)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("No downloads yet").font(.system(size: 15, weight: .semibold))
                        Text("Saved videos and audio will appear here.").font(.system(size: 12)).foregroundStyle(p.muted)
                    }
                }.padding(.vertical, 19)
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(queue.jobs) { job in
                            HStack(spacing: 6) {
                                TransferSummary(job: job)
                                if !job.phase.pending {
                                    IconKey("arrow.clockwise", "Retry in selected folder") {
                                        queue.retry(job.id, folder: model.folder)
                                    }
                                }
                                IconKey("xmark", job.phase.pending ? "Cancel download" : "Dismiss") {
                                    queue.cancel(job.id)
                                }.disabled(job.phase == .cancelling)
                            }.frame(minHeight: job.phase.pending ? 68 : 92)
                        }
                        if !queue.history.isEmpty {
                            Text("Saved").font(.system(size: 12, weight: .medium))
                                .foregroundStyle(p.muted).frame(height: 28)
                            ForEach(queue.history) { file in
                                SavedRow(queue: queue, file: file).frame(height: 56)
                            }
                        }
                    }.padding(.trailing, 4)
                }.frame(height: listHeight)
            }
            FolderButton(model: model)
            Button { model.home(resetInput: true) } label: {
                Label("New download", systemImage: "plus").frame(maxWidth: .infinity)
            }.buttonStyle(KeyStyle(primary: queue.jobs.isEmpty && queue.history.isEmpty, height: 40))
        }
    }
}
