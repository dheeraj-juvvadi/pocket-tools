import AppKit
import SwiftUI
import PocketEngine

struct CollectionPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @State private var query = ""
    @State private var selecting = false
    @State private var hovered: String?
    private var p: Palette { Palette(scheme) }
    private var items: [MediaItem] {
        let all = model.collection?.items ?? []
        return query.isEmpty ? all : all.filter {
            $0.title.localizedCaseInsensitiveContains(query) || $0.source.localizedCaseInsensitiveContains(query)
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let collection = model.collection {
                HStack(spacing: 10) {
                    Text(collection.hasMore ? "First 100 · \(collection.title)" : collection.title)
                        .font(.system(size: 12, weight: .medium)).lineLimit(1).foregroundStyle(p.muted)
                    Spacer(minLength: 4)
                    if selecting {
                        Button(model.batchIDs.count == collection.items.count ? "Clear" : "All") {
                            if model.batchIDs.count == collection.items.count { model.batchIDs.removeAll() }
                            else { model.batchIDs = Set(collection.items.map(\.id)) }
                        }.buttonStyle(.plain).foregroundStyle(p.active)
                    }
                    Button(selecting ? "Done" : "Select") {
                        selecting.toggle()
                        model.batchIDs.removeAll()
                    }.buttonStyle(.plain).foregroundStyle(p.active)
                }.font(.system(size: 12, weight: .semibold))
                if collection.items.count > 6 {
                    TextField("Search videos", text: $query).textFieldStyle(.roundedBorder)
                }
            }
            if items.isEmpty {
                Text("No matches").foregroundStyle(p.muted).frame(height: 60)
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(items) { item in
                            Button {
                                if selecting { model.toggleBatch(item) } else { model.resolve(item) }
                            } label: {
                                HStack(spacing: 11) {
                                    Poster(item: item, width: 86)
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(item.title).font(.system(size: 13, weight: .semibold))
                                            .multilineTextAlignment(.leading).lineLimit(2)
                                        Text(item.source).font(.system(size: 11)).foregroundStyle(p.muted).lineLimit(1)
                                    }
                                    Spacer(minLength: 0)
                                    let selected = model.batchIDs.contains(item.id)
                                    Image(systemName: selecting ? (selected ? "checkmark.circle.fill" : "circle") : "chevron.forward")
                                        .font(.system(size: selecting ? 17 : 11, weight: .medium))
                                        .foregroundStyle(selected ? p.active : p.muted)
                                }
                                .padding(.horizontal, 6).frame(height: 66)
                                .background(hovered == item.id ? p.key : .clear, in: RoundedRectangle(cornerRadius: 12))
                                .contentShape(Rectangle())
                            }
                            .onHover { hovered = $0 ? item.id : nil }
                            .buttonStyle(.plain)
                        }
                    }
                }
                .frame(height: min(340, 66 * CGFloat(items.count)))
                .scrollIndicators(.automatic)
                .padding(.horizontal, -6)
            }
            if selecting {
                Divider()
                HStack {
                    Picker("Quality limit", selection: $model.batchChoice) {
                        ForEach(PreferredQuality.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }.labelsHidden().fixedSize()
                    Spacer()
                    Button {
                        model.startBatch()
                    } label: {
                        Label(model.batchIDs.isEmpty ? "Download" : "Download \(model.batchIDs.count)", systemImage: "arrow.down")
                    }.buttonStyle(KeyStyle(primary: true)).disabled(model.batchIDs.isEmpty)
                }
            }
            FolderButton(model: model)
        }
    }
}

struct FormatPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    private var p: Palette { Palette(scheme) }
    var body: some View {
        VStack(alignment: .leading, spacing: 15) {
            if let item = model.current, let quality = model.chosen {
                HStack(spacing: 13) {
                    Poster(item: item, width: 110)
                    VStack(alignment: .leading, spacing: 5) {
                        Text(item.title).font(.system(size: 14, weight: .semibold)).tracking(-0.2)
                            .lineLimit(2).fixedSize(horizontal: false, vertical: true)
                        Text(item.source).font(.system(size: 12, weight: .medium))
                            .lineLimit(1).foregroundStyle(p.muted)
                    }
                }
                if Set(item.qualities.map(\.kind)).count > 1 {
                    Picker("Save as", selection: Binding(
                        get: { quality.kind },
                        set: { kind in
                            model.chosen = model.preferred.preferred(in: item.qualities.filter { $0.kind == kind })
                        }
                    )) {
                        Label("Video", systemImage: "video").tag(Quality.Kind.video)
                        Label("Audio only", systemImage: "waveform").tag(Quality.Kind.audio)
                    }.labelsHidden().pickerStyle(.segmented).controlSize(.large)
                } else { Divider() }
                VStack(alignment: .leading, spacing: 8) {
                    HStack(alignment: .firstTextBaseline) {
                        Text(quality.label)
                            .font(.system(size: 37, weight: .semibold)).tracking(-1.6).monospacedDigit()
                            .lineLimit(1).minimumScaleFactor(0.66)
                            .contentTransition(.numericText())
                            .animation(reduced ? nil : .easeOut(duration: 0.12), value: quality.id)
                        Spacer()
                        if let size = Display.size(quality) {
                            Text(size).font(.system(size: 16, weight: .semibold)).monospacedDigit().lineLimit(1)
                        }
                    }
                    HStack(spacing: 7) {
                        Text(quality.fileExtension.uppercased())
                        if let codec = quality.codec { Text("·"); Text(codec) }
                        if let fps = quality.fps, quality.kind == .video {
                            Text("·"); Text("\(Int(fps.rounded())) fps")
                        }
                        Spacer()
                        if quality.bytes == nil { Text("Size unavailable") }
                        else if quality.estimated { Text("Estimated") }
                    }
                    .font(.system(size: 12, weight: .medium)).foregroundStyle(p.muted)
                    if model.selectable.count > 1 {
                        QualityRuler(choices: model.selectable, selected: model.selection, choose: model.choose)
                            .padding(.top, 3)
                    }
                }
                FolderButton(model: model)
                Button {
                    model.startSelected()
                } label: {
                    Label(quality.kind == .video ? "Download video" : "Download audio", systemImage: "arrow.down.to.line")
                        .frame(maxWidth: .infinity)
                }.buttonStyle(KeyStyle(primary: true, height: 43)).keyboardShortcut(.return, modifiers: [])
            }
        }
    }
}

struct TransferSummary: View {
    let job: Transfer
    @Environment(\.colorScheme) private var scheme
    private var p: Palette { Palette(scheme) }
    private var status: String {
        switch job.phase {
        case .queued: return "Queued"
        case .preparing: return "Preparing…"
        case .cancelling: return "Stopping…"
        case .failed(let message): return message
        case .transferring(let value):
            if value.stage == .processing { return "Finishing file…" }
            var parts: [String] = []
            if let fraction = value.fraction { parts.append("\(Int(fraction * 100))%") }
            else if let bytes = value.downloadedBytes { parts.append(Display.bytes(bytes)) }
            if let speed = value.bytesPerSecond, speed < 1e15 { parts.append("\(Display.bytes(Int64(speed)))/s") }
            if let eta = value.eta { parts.append("\(Display.time(eta)) left") }
            return parts.isEmpty ? "Downloading…" : parts.joined(separator: " · ")
        }
    }
    var body: some View {
        HStack(spacing: 11) {
            Poster(item: job.item, width: 72)
            VStack(alignment: .leading, spacing: 5) {
                Text(job.item.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                HStack(spacing: 6) {
                    if job.phase.pending {
                        Text(job.selected?.label ?? job.request.label).foregroundStyle(p.active)
                    }
                    Text(status).lineLimit(job.phase.pending ? 1 : 3).foregroundStyle(p.muted)
                        .fixedSize(horizontal: false, vertical: true)
                }.font(.system(size: 11, weight: .medium)).monospacedDigit()
                if case .transferring(let value) = job.phase {
                    if let progress = value.fraction {
                        GeometryReader { geo in
                            Capsule().fill(p.key).overlay(alignment: .leading) {
                                Capsule().fill(p.orange).frame(width: max(3, geo.size.width * min(1, max(0, progress))))
                            }
                        }.frame(height: 3)
                    } else { ProgressView().progressViewStyle(.linear).controlSize(.small) }
                }
            }
            Spacer(minLength: 0)
        }
    }
}
