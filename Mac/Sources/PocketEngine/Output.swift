import Darwin
import Foundation

/// Each operation writes into a private folder on the destination volume.
/// Only the final regular media file is published, with a no-replace rename.
struct Output {
    let folder: URL
    let staging: URL

    init(folder: URL) throws {
        guard FolderAccess.permits(folder),
              (try? folder.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true else {
            throw EngineError.folderUnavailable
        }
        self.folder = folder
        staging = folder.appendingPathComponent(".pocket-" + UUID().uuidString, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: false,
                                                    attributes: [.posixPermissions: 0o700])
        } catch let error as CocoaError where error.code == .fileWriteOutOfSpace {
            throw EngineError.storageFull
        } catch {
            throw EngineError.folderUnavailable
        }
    }

    func removeStaging() {
        guard FolderAccess.permits(staging) else { return }
        try? FileManager.default.removeItem(at: staging)
    }

    func save(_ data: Data, item: MediaItem, kind: Quality.Kind) throws -> URL {
        let lines = String(decoding: data, as: UTF8.self).split(whereSeparator: \.isNewline)
        let files = lines.filter { $0.hasPrefix("S|") }
        if let expected = item.sourceID, let idLine = lines.first(where: { $0.hasPrefix("I|") }),
           let id = try? JSONDecoder().decode(String.self, from: Data(idLine.dropFirst(2).utf8)), expected != id {
            throw EngineError.sourceChanged
        }
        guard files.count == 1, let line = files.first,
              let path = try? JSONDecoder().decode(String.self, from: Data(line.dropFirst(2).utf8)),
              path.hasPrefix("/") else { throw EngineError.missingOutput }
        let media = URL(fileURLWithPath: path, isDirectory: false)
        guard FolderAccess.permits(media), FolderAccess.permits(staging) else { throw EngineError.folderUnavailable }
        let ext = media.pathExtension.lowercased()
        guard MediaExtensions.accepts(ext),
              media.deletingLastPathComponent().resolvingSymlinksInPath().path == staging.resolvingSymlinksInPath().path,
              let values = try? media.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
              values.isRegularFile == true, values.isSymbolicLink != true, (values.fileSize ?? 0) > 0 else {
            throw EngineError.missingOutput
        }
        let title = Self.fileName(item.title, ext: ext, kind: kind)
        for index in 1...10_000 {
            let name = index == 1 ? title : "\(title) (\(index))"
            let target = folder.appendingPathComponent("\(name).\(ext)")
            if renamex_np(media.path, target.path, UInt32(RENAME_EXCL)) == 0 { return target }
            switch errno {
            case EEXIST: continue
            case ENOSPC, EDQUOT: throw EngineError.storageFull
            default: throw EngineError.folderUnavailable
            }
        }
        throw EngineError.folderUnavailable
    }

    private static func fileName(_ raw: String, ext: String, kind: Quality.Kind) -> String {
        let disallowed = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/:\\"))
        let trim = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "."))
        var title = raw.components(separatedBy: disallowed).joined(separator: " ")
            .split(whereSeparator: \.isWhitespace).joined(separator: " ").trimmingCharacters(in: trim)
        if title.lowercased().hasSuffix("." + ext) { title.removeLast(ext.count + 1) }
        while title.utf8.count > 192 { title.removeLast() }
        title = title.trimmingCharacters(in: trim)
        return title.isEmpty ? (kind == .audio ? "Audio" : "Video") : title
    }
}
