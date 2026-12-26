import AppKit
import SwiftUI
import PocketEngine

struct CollectionPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @State private var hovered: MediaItem.ID?
    private var p: Palette { Palette(scheme) }

    var body: some View {
        let visible = model.filteredItems
        let selecting = model.selectingBatch
        VStack(alignment: .leading, spacing: 10) {
            if let collection = model.collection {
                HStack(spacing: 10) {
                    Text(collection.hasMore ? "Up to 100 per link · \(collection.title)" : collection.title)
                        .font(.system(size: 12, weight: .medium)).lineLimit(1).foregroundStyle(p.muted)
                        .help(collection.title)
                    Spacer(minLength: 4)
                    if selecting && !visible.isEmpty {
                        let allSelected = visible.allSatisfy { model.batchIDs.contains($0.id) }
                        Button(allSelected ? "Clear" : "All") { model.toggleVisibleItems() }
                            .accessibilityLabel(allSelected ? "Deselect visible videos" : "Select visible videos")
                            .fixedSize()
                    }
                    Button(selecting ? "Cancel" : "Select") {
                        model.selectingBatch.toggle()
                        model.batchIDs.removeAll()
                    }.fixedSize().frame(minHeight: 22)
                }.font(.system(size: 12, weight: .semibold)).buttonStyle(.plain).foregroundStyle(p.active)
                if collection.items.count > 6 {
                    HStack(spacing: 8) {
                        Image(systemName: "magnifyingglass").foregroundStyle(p.muted)
                        TextField("Search videos", text: $model.search).textFieldStyle(.plain)
                        if !model.search.isEmpty {
                            IconKey("xmark.circle.fill", "Clear search") { model.search = "" }
                        }
                    }.padding(.leading, 10).padding(.trailing, 3)
                        .frame(height: 34).background(p.key, in: RoundedRectangle(cornerRadius: 10))
                }
            }
            if visible.isEmpty {
                Text("No matches").foregroundStyle(p.muted).frame(height: 60)
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(visible) { item in
                            let selected = model.batchIDs.contains(item.id)
                            Button {
                                if selecting { model.toggleBatch(item) } else { model.resolve(item) }
                            } label: {
                                HStack(spacing: 12) {
                                    Poster(item: item, width: 96)
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(item.title).font(.system(size: 14, weight: .semibold))
                                            .tracking(-0.18).multilineTextAlignment(.leading).lineLimit(2)
                                        Text(details(item)).font(.system(size: 11.5)).foregroundStyle(p.muted).lineLimit(1)
                                    }
                                    Spacer(minLength: 0)
                                    let symbol = selecting ? (selected ? "checkmark.circle.fill" : "circle") : "chevron.forward"
                                    Image(systemName: symbol)
                                        .font(.system(size: selecting ? 17 : 11, weight: .medium))
                                        .foregroundStyle(selected ? p.active : p.muted)
                                        .frame(width: 20)
                                }
                                .padding(.horizontal, 7).frame(height: 70)
                                .background(hovered == item.id ? p.key : .clear, in: RoundedRectangle(cornerRadius: 11))
                                .contentShape(Rectangle())
                            }
                            .onHover { hovered = $0 ? item.id : nil }
                            .buttonStyle(.plain)
                            .accessibilityLabel([item.title, details(item), item.duration.map(Display.time)]
                                .compactMap { $0 }.joined(separator: ", "))
                            .accessibilityAddTraits(selected ? .isSelected : [])
                            .help(item.title)
                        }
                    }
                }
                .frame(height: min(315, 70 * CGFloat(visible.count)))
                .scrollIndicators(.automatic)
                .padding(.horizontal, -7)
            }
            Hairline()
            if selecting {
                HStack(spacing: 8) {
                    Picker("Quality limit", selection: $model.batchChoice) {
                        ForEach(PreferredQuality.allCases, id: \.self) { option in
                            Text(option == .compact || option == .hd ? "Up to " + option.rawValue : option.rawValue)
                                .tag(option)
                        }
                    }.labelsHidden().fixedSize()
                    Spacer(minLength: 4)
                    Button { model.startBatch() } label: {
                        Label(model.batchIDs.isEmpty ? "Save selected" : "Save \(model.batchIDs.count)",
                              systemImage: "arrow.down.to.line")
                    }
                    .buttonStyle(KeyStyle(primary: true)).disabled(model.batchIDs.isEmpty)
                    .keyboardShortcut(.return, modifiers: [])
                }
            }
            FolderButton(model: model)
        }
    }

    private func details(_ item: MediaItem) -> String {
        guard let best = item.qualities.last(where: { $0.kind == .video }), let height = best.height else { return item.source }
        return item.source + "  ·  " + (height == 2160 || height == 4320 ? best.shortLabel : best.label)
    }
}

struct FormatPanel: View {
    @Bindable var model: PanelModel
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    private var p: Palette { Palette(scheme) }

    var body: some View {
        if let item = model.current, let quality = model.chosen {
            let inputs = model.selectable
            let hasMode = Set(item.qualities.map(\.kind)).count > 1
            VStack(spacing: 0) {
                MediaHeader(model: model, item: item)
                if hasMode {
                    MediaMode(model: model, current: quality.kind)
                        .padding(.top, 15)
                }
                VStack(spacing: 2) {
                    let reading = quality.readout
                    HStack(alignment: .firstTextBaseline, spacing: reading.unit == "kbps" ? 5 : 1) {
                        Text(reading.value)
                            .font(.system(size: reading.value.count > 5 ? 42 : 54, weight: .medium))
                            .tracking(-2.3).monospacedDigit().lineLimit(1)
                            .contentTransition(reduced ? .identity : .numericText())
                        if !reading.unit.isEmpty {
                            Text(reading.unit)
                                .font(.system(size: reading.unit == "kbps" ? 21 : 30, weight: .medium))
                                .tracking(-0.9).foregroundStyle(p.ink.opacity(0.82))
                        }
                    }
                    .animation(reduced ? nil : .snappy(duration: 0.15, extraBounce: 0), value: quality.id)
                    .frame(height: 61)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(quality.kind == .video ? quality.label : reading.value + " " + reading.unit)
                    Text(quality.facts)
                        .font(.system(size: 12, weight: .medium)).monospacedDigit()
                        .foregroundStyle(p.muted).lineLimit(1).minimumScaleFactor(0.86)
                }
                .padding(.horizontal, 18)
                .padding(.top, hasMode ? 7 : 15)
                if inputs.count > 1 {
                    QualityRuler(choices: inputs, selected: model.selection, choose: model.choose)
                        .padding(.top, 4)
                }
                HStack(spacing: 12) {
                    FolderButton(model: model)
                    Spacer(minLength: 0)
                    Button { model.startSelected() } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "arrow.down.to.line").font(.system(size: 14, weight: .semibold))
                            if let size = Display.size(quality) {
                                Text("Save · \(size)").monospacedDigit()
                            } else {
                                Text(quality.kind == .video ? "Save video" : "Save audio")
                            }
                        }
                        .frame(minWidth: 119)
                    }
                    .buttonStyle(KeyStyle(primary: true, height: 43, radius: 14, padding: 16))
                    .keyboardShortcut(.return, modifiers: [])
                    .fixedSize().layoutPriority(1)
                    .help(quality.estimated ? "Save to \(model.folder.lastPathComponent). Size is estimated." :
                            "Save to \(model.folder.lastPathComponent)")
                }
                .padding(.horizontal, 18)
                .padding(.top, inputs.count > 1 ? 8 : 24)
                .padding(.bottom, 17)
            }
            .onMoveCommand { direction in
                if direction == .left || direction == .down { model.stepQuality(-1) }
                if direction == .right || direction == .up { model.stepQuality(1) }
            }
        }
    }
}

private struct MediaHeader: View {
    let model: PanelModel
    let item: MediaItem
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var opaque
    private var p: Palette { Palette(scheme) }

    var body: some View {
        let cover = item.thumbnail != nil || item.previewMediaURL != nil
        let edge = p.dark ? p.paper : Color(pocket: 0x090C0F)
        ZStack {
            Artwork(item: item, large: true)
            LinearGradient(colors: [.black.opacity(0.36), .clear, .clear],
                           startPoint: .bottomLeading, endPoint: .topTrailing)
            LinearGradient(stops: [
                .init(color: .black.opacity(0.36), location: 0),
                .init(color: .clear, location: 0.28),
                .init(color: .clear, location: 0.43),
                .init(color: edge.opacity(0.72), location: 0.78),
                .init(color: edge, location: 1)
            ], startPoint: .top, endPoint: .bottom)
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Button { model.back() } label: {
                        Image(systemName: "chevron.backward")
                            .font(.system(size: 14, weight: .semibold)).frame(width: 33, height: 33)
                            .background(navigationFill, in: Circle())
                            .overlay(Circle().strokeBorder(.white.opacity(0.16), lineWidth: 0.75))
                    }
                    .accessibilityLabel("Back").help("Back")
                    Spacer()
                    if model.canGoToCollection {
                        Button { model.back() } label: {
                            Label("\(model.collection?.items.count ?? 0) videos", systemImage: "rectangle.on.rectangle")
                                .font(.system(size: 12, weight: .medium))
                                .padding(.horizontal, 12).frame(height: 31)
                                .background(navigationFill, in: Capsule(style: .circular))
                                .overlay(Capsule(style: .circular).strokeBorder(.white.opacity(0.16), lineWidth: 0.75))
                                .clipShape(Capsule(style: .circular))
                        }.help("Choose another video")
                    } else {
                        Button { model.go(to: .transfers) } label: {
                            Image(systemName: "arrow.down.circle").font(.system(size: 16, weight: .medium))
                                .frame(width: 33, height: 33).background(navigationFill, in: Circle())
                                .overlay(Circle().strokeBorder(.white.opacity(0.16), lineWidth: 0.75))
                        }.accessibilityLabel("Downloads").help("Downloads")
                    }
                }.buttonStyle(.plain)
                Spacer(minLength: 0)
                VStack(alignment: .leading, spacing: 4) {
                    Text(item.title)
                        .font(.system(size: 23, weight: .semibold)).tracking(-0.68)
                        .multilineTextAlignment(.leading).lineLimit(2).truncationMode(.tail)
                        .help(item.title).accessibilityAddTraits(.isHeader)
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        Text(item.source).lineLimit(1)
                        Spacer(minLength: 6)
                        if let duration = item.duration {
                            Text(Display.time(duration)).font(.system(size: 11.5, weight: .medium, design: .monospaced))
                        }
                    }.font(.system(size: 12, weight: .medium)).foregroundStyle(Color(pocket: 0xCCD6DF))
                }
                .padding(.horizontal, 3)
                .shadow(color: .black.opacity(0.52), radius: 3, y: 1)
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 16).padding(.top, 13).padding(.bottom, p.dark ? 9 : 16)
        }
        .frame(height: cover ? 204 : (item.title.count > 24 ? 157 : 129))
        .clipped()
    }

    private var navigationFill: Color { Color(pocket: 0x080C11).opacity(opaque ? 1 : 0.67) }
}

private struct MediaMode: View {
    let model: PanelModel
    let current: Quality.Kind
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Namespace private var segment
    @State private var hovered: Quality.Kind?
    private var p: Palette { Palette(scheme) }

    var body: some View {
        HStack(spacing: 0) {
            option("Video", kind: .video)
            option("Audio", kind: .audio)
        }
        .padding(3).background(p.key, in: Capsule(style: .circular))
        .overlay(Capsule(style: .circular).strokeBorder(p.ink.opacity(0.06), lineWidth: 0.75))
        .clipShape(Capsule(style: .circular))
        .animation(reduced ? nil : .snappy(duration: 0.19, extraBounce: 0), value: current)
        .accessibilityElement(children: .contain).accessibilityLabel("Save as")
    }

    private func option(_ title: String, kind: Quality.Kind) -> some View {
        let active = current == kind
        return Button { model.chooseKind(kind) } label: {
            Text(title).font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(active || hovered == kind ? p.ink : p.muted)
                .frame(width: 82, height: 28)
                .background {
                    if active {
                        Capsule(style: .circular).fill(p.selected)
                            .overlay(Capsule(style: .circular).strokeBorder(p.ink.opacity(0.08), lineWidth: 0.75))
                            .clipShape(Capsule(style: .circular))
                            .matchedGeometryEffect(id: "selected", in: segment)
                    }
                }
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .onHover { hovered = $0 ? kind : nil }
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}
