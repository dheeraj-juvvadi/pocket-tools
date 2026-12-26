import PocketEngine
import SwiftUI

/// Project the same circular scale for drawing, pointer tracking and hit testing.
/// Only major marks represent available files. Keep their centres under the labels.
struct QualityScale {
    let width: CGFloat
    let count: Int
    let radius: CGFloat
    let halfAngle: CGFloat
    static let rim: CGFloat = 15
    static let labelInset: CGFloat = 52
    static let height: CGFloat = 106

    init(width: CGFloat, count: Int) {
        self.width = max(1, width)
        self.count = max(1, count)
        radius = max(120, width * 1.76)
        let halfSpan = max(0, width * 0.5 - 33)
        halfAngle = asin(min(0.4, halfSpan / (radius - Self.labelInset)))
    }

    var centre: CGPoint { .init(x: width / 2, y: Self.rim + radius) }
    var step: CGFloat { 2 * halfAngle / CGFloat(max(1, count - 1)) }

    func angle(for index: CGFloat) -> CGFloat {
        count > 1 ? index * step - halfAngle : 0
    }
    func angle(at x: CGFloat) -> CGFloat {
        guard x.isFinite else { return 0 }
        let unit = (x - centre.x) / (radius - Self.labelInset)
        return max(-halfAngle, min(halfAngle, asin(max(-1, min(1, unit)))))
    }
    func index(at x: CGFloat) -> Int {
        guard count > 1, step > 0 else { return 0 }
        return max(0, min(count - 1, Int(((angle(at: x) + halfAngle) / step).rounded())))
    }
    func point(at angle: CGFloat, inset: CGFloat) -> CGPoint {
        CGPoint(x: centre.x + sin(angle) * (radius - inset),
                y: centre.y - cos(angle) * (radius - inset))
    }
    func label(at index: Int) -> CGPoint {
        point(at: angle(for: CGFloat(index)), inset: Self.labelInset)
    }
    func visibleLabels(selected: Int) -> Set<Int> {
        guard (0..<count).contains(selected) else { return [] }
        var visible: Set<Int> = [selected]
        for index in [0, count - 1] + Array(0..<count) {
            let x = label(at: index).x
            if visible.allSatisfy({ abs(label(at: $0).x - x) > 38 }) { visible.insert(index) }
        }
        return visible
    }
}

struct QualityRuler: View {
    let choices: [Quality]
    let selected: Int
    let choose: (Int) -> Void
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @FocusState private var focused: Bool
    @GestureState private var cursor: CGFloat?
    @State private var hover: Int?

    var body: some View {
        let p = Palette(scheme)
        GeometryReader { proxy in
            let scale = QualityScale(width: proxy.size.width, count: choices.count)
            let angle = cursor.map { scale.angle(at: $0) } ?? scale.angle(for: CGFloat(selected))
            let visible = scale.visibleLabels(selected: selected)
            ZStack(alignment: .topLeading) {
                EtchedScale(scale: scale, p: p)
                Needle(color: p.active, focused: focused, dark: p.dark)
                    .frame(width: scale.width, height: QualityScale.height)
                    .rotationEffect(.radians(angle), anchor: .init(x: 0.5, y: scale.centre.y / QualityScale.height))
                    .animation(reduced || cursor != nil ? nil : .snappy(duration: 0.2, extraBounce: 0), value: angle)
                ForEach(choices.indices, id: \.self) { i in
                    if visible.contains(i) {
                        Text(choices[i].shortLabel)
                            .font(.system(size: 12, weight: selected == i ? .semibold : .medium))
                            .monospacedDigit().lineLimit(1).fixedSize()
                            .foregroundStyle(selected == i ? p.active : hover == i ? p.ink : p.muted)
                            .position(scale.label(at: i))
                    }
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0)
                .updating($cursor) { value, cursor, transaction in
                    transaction.animation = nil
                    cursor = value.location.x
                }
                .onChanged {
                    focused = true
                    choose(scale.index(at: $0.location.x))
                }
                .onEnded { choose(scale.index(at: $0.location.x)) })
            .onContinuousHover { event in
                switch event {
                case .active(let location): hover = scale.index(at: location.x)
                case .ended: hover = nil
                }
            }
        }
        .frame(height: QualityScale.height)
        .focusable().focused($focused).focusEffectDisabled()
        .onKeyPress(.leftArrow) { adjust(-1); return .handled }
        .onKeyPress(.downArrow) { adjust(-1); return .handled }
        .onKeyPress(.rightArrow) { adjust(1); return .handled }
        .onKeyPress(.upArrow) { adjust(1); return .handled }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Video quality")
        .accessibilityValue(choices.indices.contains(selected) ? choices[selected].label : "")
        .accessibilityAdjustableAction { direction in adjust(direction == .increment ? 1 : -1) }
        .help("Click, drag, or use the arrow keys to choose quality")
    }

    private func adjust(_ direction: Int) { choose(max(0, min(choices.count - 1, selected + direction))) }
}

private struct EtchedScale: View {
    let scale: QualityScale
    let p: Palette

    var body: some View {
        Canvas { context, size in
            let radius = scale.radius
            let disk = Path(ellipseIn: CGRect(x: scale.centre.x - radius, y: QualityScale.rim,
                                              width: radius * 2, height: radius * 2))
            let gradient = Gradient(stops: [
                .init(color: Color(pocket: p.dark ? 0x38393B : 0xCFD9E0), location: 0),
                .init(color: Color(pocket: p.dark ? 0x222326 : 0xE4EAEE), location: 0.11),
                .init(color: p.paper, location: 1)
            ])
            context.fill(disk, with: .linearGradient(gradient, startPoint: .init(x: size.width / 2, y: QualityScale.rim),
                                                     endPoint: .init(x: size.width / 2, y: size.height)))
            context.stroke(disk, with: .color(p.ink.opacity(0.19)), lineWidth: 0.7)
            let parts = max(1, min(50, Int((scale.step * radius / 6).rounded())))
            let count = (scale.count - 1) * parts
            guard count > 0 else { return }
            for index in -parts...(count + parts) {
                let major = (0...count).contains(index) && index.isMultiple(of: parts)
                let mid = parts > 2 && index.isMultiple(of: max(1, parts / 2))
                let angle = scale.angle(for: CGFloat(index) / CGFloat(parts))
                let length: CGFloat = major ? 29 : mid ? 19 : 13
                let start = scale.point(at: angle, inset: 7)
                var line = Path()
                line.move(to: start)
                line.addLine(to: scale.point(at: angle, inset: length))
                let ink = major ? p.ink.opacity(0.84) : p.muted.opacity(mid ? 0.74 : 0.43)
                context.stroke(line, with: .color(ink), lineWidth: major ? 1.4 : 0.95)
            }
        }
    }
}

private struct Needle: View {
    let color: Color
    let focused: Bool
    let dark: Bool

    var body: some View {
        Canvas { context, size in
            let x = size.width / 2
            let rim = QualityScale.rim
            let light = color.opacity(dark ? 0.26 : 0.13)
            context.fill(Path(ellipseIn: CGRect(x: x - 34, y: rim - 20, width: 68, height: 68)),
                         with: .radialGradient(Gradient(colors: [light, .clear]),
                                               center: CGPoint(x: x, y: rim + 10), startRadius: 1, endRadius: 34))
            var tip = Path()
            tip.move(to: .init(x: x - 4, y: rim - 11))
            tip.addLine(to: .init(x: x + 4, y: rim - 11))
            tip.addLine(to: .init(x: x, y: rim - 5))
            tip.closeSubpath()
            context.fill(tip, with: .color(color))
            let pointer = CGRect(x: x - 1.35, y: rim, width: 2.7, height: 34)
            context.fill(Path(roundedRect: pointer, cornerRadius: 1.35), with: .color(color))
            if focused {
                context.stroke(Path(roundedRect: pointer.insetBy(dx: -4, dy: -3), cornerRadius: 5),
                               with: .color(color.opacity(0.88)), lineWidth: 1.2)
            }
        }
    }
}
