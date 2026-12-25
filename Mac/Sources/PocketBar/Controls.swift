import AppKit
import ImageIO
import SwiftUI
import PocketEngine

struct Palette {
    let dark: Bool
    init(_ scheme: ColorScheme) { dark = scheme == .dark }
    var paper: Color { dark ? Color(white: 0.074) : Color(white: 0.977) }
    var key: Color { dark ? Color(white: 0.144) : Color(white: 0.915) }
    var ink: Color { dark ? Color(white: 0.974) : Color(white: 0.09) }
    var muted: Color { dark ? Color(white: 0.665) : Color(white: 0.37) }
    var hairline: Color { ink.opacity(0.105) }
    var orange: Color { Color(red: 1, green: 0.47, blue: 0.23) }
    var active: Color { dark ? orange : Color(red: 0.72, green: 0.238, blue: 0.034) }
}

struct KeyStyle: ButtonStyle {
    var primary = false
    var height: CGFloat = 38
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reducedMotion
    func makeBody(configuration: Configuration) -> some View {
        let palette = Palette(scheme)
        configuration.label
            .font(.system(size: 13, weight: .semibold))
            .lineLimit(1)
            .foregroundStyle(primary ? Color.black.opacity(0.93) : palette.ink)
            .padding(.horizontal, 13)
            .frame(height: height)
            .background(primary ? palette.orange : palette.key, in: RoundedRectangle(cornerRadius: 12))
            .brightness(configuration.isPressed ? -0.08 : 0)
            .scaleEffect(configuration.isPressed && !reducedMotion ? 0.978 : 1)
            .opacity(enabled ? 1 : 0.48)
    }
}

struct IconKey: View {
    let symbol: String
    let help: String
    let action: () -> Void
    @State private var hover = false
    @Environment(\.colorScheme) private var scheme
    init(_ symbol: String, _ help: String, action: @escaping () -> Void) {
        self.symbol = symbol
        self.help = help
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 14, weight: .medium))
                .foregroundStyle(hover ? Palette(scheme).ink : Palette(scheme).muted)
                .frame(width: 30, height: 30)
                .background(Palette(scheme).ink.opacity(hover ? 0.08 : 0), in: Circle())
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hover = $0 }
        .accessibilityLabel(help)
        .help(help)
    }
}

struct QualityRuler: View {
    let choices: [Quality]
    let selected: Int
    let choose: (Int) -> Void
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @FocusState private var focused: Bool
    @State private var scrolling = false

    var body: some View {
        let palette = Palette(scheme)
        GeometryReader { geometry in
            let inset: CGFloat = 19
            let width = max(1, geometry.size.width - 2 * inset)
            let intervals = max(1, choices.count - 1)
            let x = inset + width * CGFloat(selected) / CGFloat(intervals)
            let sections = max(1, min(10, Int(width / (6 * CGFloat(intervals)))))
            let count = intervals * sections
            ZStack(alignment: .topLeading) {
                Canvas { context, _ in
                    for index in 0...count {
                        let major = index.isMultiple(of: sections)
                        let height: CGFloat = major ? 19 : 8
                        let tickX = inset + width * CGFloat(index) / CGFloat(count)
                        let tick = CGRect(x: tickX - 0.85, y: 22 - height / 2, width: 1.7, height: height)
                        let colour = tickX <= x ? palette.active : palette.muted
                        context.fill(Path(roundedRect: tick, cornerRadius: 1),
                                     with: .color(colour.opacity(major ? 0.95 : 0.49)))
                    }
                }
                Capsule().fill(palette.orange).frame(width: 5, height: 32)
                    .overlay(Capsule().stroke(palette.paper, lineWidth: 1))
                    .overlay(Capsule().stroke(focused ? palette.active : .clear, lineWidth: 1).padding(-3))
                    .position(x: x, y: 22)
                    .animation(scrolling || reduced ? nil : .snappy(duration: 0.16), value: selected)
                ForEach(choices.indices, id: \.self) { i in
                    let at = inset + width * CGFloat(i) / CGFloat(intervals)
                    if width / CGFloat(intervals) >= 47 || i == 0 || i == intervals {
                        Text(choices[i].label)
                            .font(.system(size: 10, weight: selected == i ? .semibold : .medium))
                            .monospacedDigit()
                            .foregroundStyle(selected == i ? palette.active : palette.muted)
                            .lineLimit(1).fixedSize()
                            .position(x: at, y: 49)
                    }
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { drag in
                scrolling = true
                let unit = max(0, min(1, (drag.location.x - inset) / width))
                choose(Int((unit * CGFloat(intervals)).rounded()))
            }.onEnded { _ in scrolling = false })
        }
        .frame(height: 62)
        .focusable().focused($focused).focusEffectDisabled()
        .onKeyPress(.leftArrow) { choose(max(0, selected - 1)); return .handled }
        .onKeyPress(.rightArrow) { choose(min(choices.count - 1, selected + 1)); return .handled }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Video quality")
        .accessibilityValue(choices.indices.contains(selected) ? choices[selected].label : "")
        .accessibilityAdjustableAction { direction in
            choose(max(0, min(choices.count - 1, selected + (direction == .increment ? 1 : -1))))
        }
    }
}

/// Thumbnails use a small memory-only cache. No URLs or page data go to disk.
private actor ThumbnailStore {
    static let shared = ThumbnailStore()
    private let memory = NSCache<NSURL, NSData>()
    private let client: URLSession

    private init() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForResource = 12
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        configuration.httpMaximumConnectionsPerHost = 3
        client = URLSession(configuration: configuration)
        memory.totalCostLimit = 6 * 1024 * 1024
        memory.countLimit = 44
    }

    func thumbnail(_ url: URL) async -> CGImage? {
        guard (try? Downloader.validatedURL(url.absoluteString)) != nil else { return nil }
        var data = Data()
        if let cached = memory.object(forKey: url as NSURL) {
            data = cached as Data
        } else {
            let limit = 3 * 1024 * 1024
            guard let (bytes, response) = try? await client.bytes(from: url),
                  let http = response as? HTTPURLResponse, http.statusCode == 200,
                  response.expectedContentLength <= limit else { return nil }
            do {
                for try await byte in bytes {
                    if data.count >= limit || Task.isCancelled { return nil }
                    data.append(byte)
                }
            } catch { return nil }
            memory.setObject(data as NSData, forKey: url as NSURL, cost: data.count)
        }
        guard !Task.isCancelled, let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceCreateThumbnailWithTransform: true,
                                        kCGImageSourceThumbnailMaxPixelSize: 540]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }
}

struct Poster: View {
    let item: MediaItem
    var width: CGFloat = 80
    @Environment(\.colorScheme) private var scheme
    @State private var image: CGImage?
    var body: some View {
        let palette = Palette(scheme)
        let height = width * 9 / 16
        ZStack {
            palette.key
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFill()
            } else {
                Image(systemName: item.qualities.first?.kind == .audio ? "waveform" : "film")
                    .font(.system(size: width > 98 ? 20 : 15))
                    .foregroundStyle(palette.muted)
            }
        }
        .frame(width: width, height: height)
        .clipped()
        .overlay(alignment: .bottomTrailing) {
            if let duration = item.duration {
                Text(Display.time(duration)).font(.system(size: 10, weight: .semibold)).monospacedDigit()
                    .foregroundStyle(.white).padding(.horizontal, 4).padding(.vertical, 2)
                    .background(.black.opacity(0.72), in: RoundedRectangle(cornerRadius: 4))
                    .padding(4)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 9))
        .task(id: item.thumbnail) {
            image = nil
            if let url = item.thumbnail {
                let result = await ThumbnailStore.shared.thumbnail(url)
                if !Task.isCancelled { image = result }
            }
        }
        .accessibilityHidden(true)
    }
}
