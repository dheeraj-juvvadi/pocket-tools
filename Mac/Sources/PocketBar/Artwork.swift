import AppKit
import ImageIO
import PocketEngine
import SwiftUI

/// Keep a small cache of display-size images, with no persisted URLs or cookies.
@MainActor
final class ArtworkCache {
    static let shared = ArtworkCache()
    private let images = NSCache<NSURL, CGImage>()
    private let loader = ArtworkLoader()

    private init() {
        images.totalCostLimit = 14 * 1_024 * 1_024
        images.countLimit = 32
    }

    func image(_ url: URL?) -> CGImage? {
        guard let url else { return nil }
        return images.object(forKey: url as NSURL)
    }

    func insert(_ image: CGImage, for url: URL) {
        images.setObject(image, forKey: url as NSURL, cost: image.bytesPerRow * image.height)
    }

    func load(_ item: MediaItem, key: URL) async -> CGImage? {
        if let cached = image(key) { return cached }
        guard !Task.isCancelled, let result = await loader.fetch(item), !Task.isCancelled else { return nil }
        insert(result, for: key)
        return result
    }
}

private actor ArtworkLoader {
    private let client: URLSession

    init() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForResource = 10
        configuration.httpShouldSetCookies = false
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.httpMaximumConnectionsPerHost = 3
        client = URLSession(configuration: configuration)
    }

    func fetch(_ item: MediaItem) async -> CGImage? {
        let data: Data
        if let url = item.thumbnail {
            guard let bytes = await readPoster(url) else { return nil }
            data = bytes
        } else {
            guard let bytes = try? await Downloader().previewImage(for: item) else { return nil }
            data = bytes
        }
        guard !Task.isCancelled, let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: 848
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    private func readPoster(_ url: URL) async -> Data? {
        let limit = 4 * 1_024 * 1_024
        guard (try? Downloader.validatedURL(url.absoluteString)) != nil,
              let (bytes, response) = try? await client.bytes(from: url),
              let http = response as? HTTPURLResponse, http.statusCode == 200,
              response.expectedContentLength <= limit else { return nil }
        var data = Data()
        if response.expectedContentLength > 0 { data.reserveCapacity(Int(response.expectedContentLength)) }
        do {
            for try await byte in bytes {
                if data.count >= limit || (data.count & 8191 == 0 && Task.isCancelled) { return nil }
                data.append(byte)
            }
        } catch { return nil }
        return data
    }
}

/// Constrain large decoded covers to the proposed size before applying aspect fill.
struct Artwork: View {
    let item: MediaItem
    var large = false
    @State private var image: CGImage?
    @State private var failed = false
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduce

    var body: some View {
        let p = Palette(scheme)
        let key = item.thumbnail ?? (large ? item.previewMediaURL : nil)
        let current = image ?? ArtworkCache.shared.image(key)
        GeometryReader { geometry in
            ZStack {
                p.key
                if let current {
                    Image(decorative: current, scale: 1)
                        .resizable().scaledToFill()
                        .frame(width: geometry.size.width, height: geometry.size.height)
                        .clipped()
                        .transition(.opacity)
                } else if !large {
                    Image(systemName: item.qualities.first?.kind == .audio ? "waveform" : "film")
                        .font(.system(size: 17, weight: .regular)).foregroundStyle(p.muted)
                } else if key != nil && !failed {
                    ProgressView().controlSize(.small).accessibilityLabel("Loading thumbnail")
                }
            }
            .frame(width: geometry.size.width, height: geometry.size.height)
        }
        .task(id: key) {
            image = nil
            failed = false
            guard let key, ArtworkCache.shared.image(key) == nil else { return }
            let result = await ArtworkCache.shared.load(item, key: key)
            guard !Task.isCancelled else { return }
            withAnimation(reduce ? nil : .easeOut(duration: 0.15)) {
                image = result
                failed = result == nil
            }
        }
        .accessibilityHidden(true)
    }
}

struct Poster: View {
    let item: MediaItem
    var width: CGFloat = 80
    var body: some View {
        Artwork(item: item)
            .frame(width: width, height: width * 9 / 16)
            .overlay(alignment: .bottomTrailing) {
                if let duration = item.duration {
                    Text(Display.time(duration)).font(.system(size: 10, weight: .medium)).monospacedDigit()
                        .foregroundStyle(.white).padding(.horizontal, 4).padding(.vertical, 2)
                        .background(.black.opacity(0.72), in: RoundedRectangle(cornerRadius: 4))
                        .padding(4)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
    }
}
