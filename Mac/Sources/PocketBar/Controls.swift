import AppKit
import SwiftUI
import PocketEngine

extension Color {
    init(pocket hex: Int) {
        self.init(.sRGB, red: Double((hex >> 16) & 255) / 255,
                  green: Double((hex >> 8) & 255) / 255, blue: Double(hex & 255) / 255)
    }
}

struct Palette {
    let dark: Bool
    init(_ scheme: ColorScheme) { dark = scheme == .dark }
    var paper: Color { Color(pocket: dark ? 0x101011 : 0xFAFAF9) }
    var key: Color { Color(pocket: dark ? 0x222224 : 0xEBEFF4) }
    var selected: Color { Color(pocket: dark ? 0x37373A : 0xFFFFFF) }
    var ink: Color { Color(pocket: dark ? 0xF6F6F9 : 0x16243B) }
    var muted: Color { Color(pocket: dark ? 0xB6B6BA : 0x536277) }
    var hairline: Color { ink.opacity(dark ? 0.105 : 0.13) }
    var active: Color { Color(pocket: dark ? 0xFF8846 : 0x145EDC) }
    var primary: Color { Color(pocket: dark ? 0xFF8846 : 0x145EDC) }
    var onPrimary: Color { Color(pocket: dark ? 0x221406 : 0xFFFFFF) }
}

struct KeyStyle: ButtonStyle {
    var primary = false
    var height: CGFloat = 36
    var radius: CGFloat = 11
    var padding: CGFloat = 13
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reducedMotion
    @State private var hover = false

    func makeBody(configuration: Configuration) -> some View {
        let p = Palette(scheme)
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        configuration.label
            .font(.system(size: 13, weight: primary ? .semibold : .medium))
            .lineLimit(1)
            .foregroundStyle(primary ? p.onPrimary : p.ink)
            .padding(.horizontal, padding)
            .frame(height: height)
            .background(primary ? p.primary : p.key, in: shape)
            .overlay(shape.strokeBorder(p.ink.opacity(primary ? 0 : 0.06), lineWidth: 0.8))
            .contentShape(shape)
            .brightness(configuration.isPressed ? -0.08 : hover && enabled ? (p.dark ? 0.06 : -0.045) : 0)
            .scaleEffect(configuration.isPressed && !reducedMotion ? 0.975 : 1)
            .opacity(enabled ? 1 : 0.46)
            .animation(reducedMotion ? nil : .easeOut(duration: 0.1), value: configuration.isPressed)
            .onHover { hover = $0 }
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
        let p = Palette(scheme)
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: 14, weight: .medium))
                .foregroundStyle(hover ? p.ink : p.muted)
                .frame(width: 30, height: 30)
                .background(p.ink.opacity(hover ? 0.08 : 0), in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .onHover { hover = $0 }
        .accessibilityLabel(help)
        .help(help)
    }
}

/// Matches the status item and the fine curved scale on the app icon.
struct PocketGlyph: View {
    var body: some View {
        Canvas { context, size in
            let unit = min(size.width, size.height) / 24
            context.scaleBy(x: unit, y: unit)
            var mark = Path()
            mark.move(to: CGPoint(x: 12, y: 2.4))
            mark.addLine(to: CGPoint(x: 12, y: 14.1))
            mark.move(to: CGPoint(x: 6.8, y: 9.7))
            mark.addLine(to: CGPoint(x: 12, y: 14.1))
            mark.addLine(to: CGPoint(x: 17.2, y: 9.7))
            mark.move(to: CGPoint(x: 2.5, y: 19.8))
            mark.addQuadCurve(to: CGPoint(x: 21.5, y: 19.8), control: CGPoint(x: 12, y: 16.4))
            mark.move(to: CGPoint(x: 12, y: 18.2))
            mark.addLine(to: CGPoint(x: 12, y: 21.5))
            context.stroke(mark, with: .foreground, style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
        }
        .accessibilityHidden(true)
    }
}

extension Quality {
    var shortLabel: String {
        switch height {
        case 2160: return "4K"
        case 4320: return "8K"
        case let h?: return String(h)
        case nil: return label
        }
    }

    var readout: (value: String, unit: String) {
        if kind == .audio {
            if let rate = audioBitrate, rate.isFinite, (1...1_000_000).contains(rate) {
                return (String(Int(rate.rounded())), "kbps")
            }
            return (fileExtension.uppercased(), "")
        }
        if height == 2160 { return ("4", "K") }
        if height == 4320 { return ("8", "K") }
        if let height { return (String(height), "p") }
        return (label, "")
    }

    var facts: String {
        let ext = fileExtension.uppercased()
        var names = readout.value == ext ? [] : [ext]
        if let codec, codec.caseInsensitiveCompare(ext) != .orderedSame { names.append(codec) }
        if kind == .video, let fps, fps.isFinite, (1...1_000).contains(fps) {
            let value = fps.formatted(.number.precision(.fractionLength(0...2)))
            names.append("\(value) fps")
        }
        if names.isEmpty { names.append(kind == .audio ? "Audio only" : "Video") }
        return names.joined(separator: "   ·   ")
    }
}
