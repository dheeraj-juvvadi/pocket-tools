import CoreGraphics
import Foundation
import ImageIO

// Render the same vector geometry independently at each Finder resolution.
func color(_ value: Int, alpha: CGFloat = 1) -> CGColor {
    CGColor(srgbRed: CGFloat((value >> 16) & 255) / 255,
            green: CGFloat((value >> 8) & 255) / 255,
            blue: CGFloat(value & 255) / 255, alpha: alpha)
}

func shell(inset: CGFloat = 0) -> CGPath {
    let path = CGMutablePath()
    let lo = 96 + inset, hi = 928 - inset
    let edge = CGFloat(340), a = 217 + inset / 2, b = 155 + inset
    path.move(to: .init(x: edge, y: lo))
    path.addLine(to: .init(x: 1024 - edge, y: lo))
    path.addCurve(to: .init(x: 1024 - b, y: b),
                  control1: .init(x: 1024 - a, y: lo), control2: .init(x: 1024 - 188, y: lo + 27))
    path.addCurve(to: .init(x: hi, y: edge),
                  control1: .init(x: hi - 27, y: 188), control2: .init(x: hi, y: a))
    path.addLine(to: .init(x: hi, y: 1024 - edge))
    path.addCurve(to: .init(x: 1024 - b, y: 1024 - b),
                  control1: .init(x: hi, y: 1024 - a), control2: .init(x: hi - 27, y: 836))
    path.addCurve(to: .init(x: 1024 - edge, y: hi),
                  control1: .init(x: 836, y: hi - 27), control2: .init(x: 1024 - a, y: hi))
    path.addLine(to: .init(x: edge, y: hi))
    path.addCurve(to: .init(x: b, y: 1024 - b),
                  control1: .init(x: a, y: hi), control2: .init(x: 188, y: hi - 27))
    path.addCurve(to: .init(x: lo, y: 1024 - edge),
                  control1: .init(x: lo + 27, y: 836), control2: .init(x: lo, y: 1024 - a))
    path.addLine(to: .init(x: lo, y: edge))
    path.addCurve(to: .init(x: b, y: b),
                  control1: .init(x: lo, y: a), control2: .init(x: lo + 27, y: 188))
    path.addCurve(to: .init(x: edge, y: lo),
                  control1: .init(x: 188, y: lo + 27), control2: .init(x: a, y: lo))
    path.closeSubpath()
    return path
}

func icon(pixels: Int, output: URL) throws {
    guard let space = CGColorSpace(name: CGColorSpace.sRGB),
          let context = CGContext(data: nil, width: pixels, height: pixels, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
          let png = CGImageDestinationCreateWithURL(output as CFURL, "public.png" as CFString, 1, nil) else {
        throw CocoaError(.fileWriteUnknown)
    }
    let scale = CGFloat(pixels) / 1024
    context.translateBy(x: 0, y: CGFloat(pixels))
    context.scaleBy(x: scale, y: -scale)
    let small = pixels <= 32
    func gradient(_ colors: [CGColor], from: CGPoint, to: CGPoint) {
        guard let ramp = CGGradient(colorsSpace: space, colors: colors as CFArray, locations: nil) else { return }
        context.drawLinearGradient(ramp, start: from, end: to, options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
    }
    context.saveGState()
    context.setShadow(offset: .init(width: 0, height: -13 * scale), blur: 24 * scale, color: color(0x000000, alpha: 0.4))
    context.addPath(shell())
    context.setFillColor(color(0x080A0C))
    context.fillPath()
    context.restoreGState()
    context.addPath(shell())
    context.clip()
    gradient([color(0x69757D), color(0x242D35), color(0x0A0E12), color(0x45515B)],
             from: .init(x: 500, y: 96), to: .init(x: 500, y: 928))
    context.addPath(shell(inset: small ? 10 : 5))
    context.clip()
    gradient([color(0x283139), color(0x11161B), color(0x06090C)],
             from: .init(x: 425, y: 100), to: .init(x: 559, y: 790))

    let centre = CGPoint(x: 512, y: 1880)
    let radius: CGFloat = 1180
    let rim = CGPath(ellipseIn: CGRect(x: centre.x - radius, y: centre.y - radius,
                                       width: radius * 2, height: radius * 2), transform: nil)
    context.saveGState()
    context.addPath(rim)
    context.clip()
    gradient([color(0x45525D), color(0x202932), color(0x101419)],
             from: .init(x: 512, y: 700), to: .init(x: 512, y: 897))
    context.restoreGState()
    context.addPath(rim)
    context.setLineWidth(small ? 18 : 4)
    context.setStrokeColor(color(0xA1B7C3))
    context.strokePath()
    context.setLineCap(.round)
    func point(_ angle: CGFloat, _ inset: CGFloat) -> CGPoint {
        .init(x: centre.x + sin(angle) * (radius - inset), y: centre.y - cos(angle) * (radius - inset))
    }
    for index in -15...15 where !small || index.isMultiple(of: 5) {
        let major = index.isMultiple(of: 5)
        let angle = CGFloat(index) * 0.025
        context.setStrokeColor(color(major ? 0xE1ECF3 : 0x778792))
        context.setLineWidth(small ? 25 : (major ? 10 : 5))
        context.move(to: point(angle, 22))
        context.addLine(to: point(angle, major ? 90 : 52))
        context.strokePath()
    }
    context.saveGState()
    context.setShadow(offset: .zero, blur: 32 * scale, color: color(0xFF6427))
    context.setStrokeColor(color(0xFFA762))
    context.setLineWidth(small ? 36 : 19)
    context.move(to: point(0, 1))
    context.addLine(to: point(0, 114))
    context.strokePath()
    context.restoreGState()

    // An inset spine and a short pair of wide, angled shoulders read at 16 px.
    let arrow = CGMutablePath()
    arrow.move(to: .init(x: 465, y: 234))
    arrow.addQuadCurve(to: .init(x: 483, y: 216), control: .init(x: 465, y: 216))
    arrow.addLine(to: .init(x: 541, y: 216))
    arrow.addQuadCurve(to: .init(x: 559, y: 234), control: .init(x: 559, y: 216))
    arrow.addLine(to: .init(x: 559, y: 485))
    arrow.addLine(to: .init(x: 707, y: 391))
    arrow.addQuadCurve(to: .init(x: 731, y: 404), control: .init(x: 731, y: 376))
    arrow.addLine(to: .init(x: 731, y: 472))
    arrow.addQuadCurve(to: .init(x: 716, y: 499), control: .init(x: 731, y: 488))
    arrow.addLine(to: .init(x: 530, y: 629))
    arrow.addQuadCurve(to: .init(x: 494, y: 629), control: .init(x: 512, y: 642))
    arrow.addLine(to: .init(x: 308, y: 499))
    arrow.addQuadCurve(to: .init(x: 293, y: 472), control: .init(x: 293, y: 488))
    arrow.addLine(to: .init(x: 293, y: 404))
    arrow.addQuadCurve(to: .init(x: 317, y: 391), control: .init(x: 293, y: 376))
    arrow.addLine(to: .init(x: 465, y: 485))
    arrow.closeSubpath()
    context.saveGState()
    context.setShadow(offset: .init(width: 0, height: -8 * scale), blur: 13 * scale, color: color(0x000000, alpha: 0.6))
    context.addPath(arrow)
    context.setFillColor(.white)
    context.fillPath()
    context.restoreGState()
    context.addPath(arrow)
    context.clip()
    gradient([color(0xFFF5E6), color(0xFFAA62), color(0xFF8D41), color(0xFF671F)],
             from: .init(x: 312, y: 310), to: .init(x: 714, y: 552))
    guard let rendered = context.makeImage() else { throw CocoaError(.fileWriteUnknown) }
    CGImageDestinationAddImage(png, rendered, nil)
    guard CGImageDestinationFinalize(png) else { throw CocoaError(.fileWriteUnknown) }
}

guard CommandLine.arguments.count == 2 else { throw CocoaError(.fileWriteInvalidFileName) }
let directory = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
for n in [16, 32, 128, 256, 512] {
    for factor in [1, 2] {
        let size = "\(n)x\(n)" + (factor == 2 ? "@2x" : "")
        try icon(pixels: n * factor, output: directory.appendingPathComponent("icon_\(size).png"))
    }
}
