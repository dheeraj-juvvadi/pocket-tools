import Darwin
import Foundation

/// Sift writes its exclusion roots locally. Pocket Bar can run independently,
/// so an absent policy is fine. An unreadable policy must never grant access.
package struct FolderAccess: Sendable {
    private let roots: Set<String>

    private static var local: FolderAccess? {
        guard let support = FileManager.default.urls(for:.applicationSupportDirectory, in:.userDomainMask).first else { return nil }
        return try? FolderAccess(file: support.appendingPathComponent("dev.dheeraj.sift/ExcludedFolders.json", isDirectory:false))
    }

    package static func permits(_ file: URL) -> Bool { local?.allows(file) == true }

    init(file: URL) throws {
        var info = stat()
        if lstat(file.path, &info) != 0 {
            guard errno == ENOENT else { throw EngineError.folderUnavailable }
            roots = []
            return
        }
        guard info.st_mode & S_IFMT == S_IFREG, (1...65_536).contains(info.st_size) else {
            throw EngineError.folderUnavailable
        }
        let paths = try JSONDecoder().decode([String].self, from:Data(contentsOf:file))
        guard paths.count <= 128, paths.allSatisfy({
            $0.hasPrefix("/") && $0.utf8.count <= 4096 && !$0.utf8.contains(0) &&
            $0 == "/" + $0.split(separator:"/").joined(separator:"/") && !$0.split(separator:"/").contains(where: { $0 == "." || $0 == ".." })
        }) else {
            throw EngineError.folderUnavailable
        }
        roots = Set(paths.map { Self.key($0) })
    }

    private static func key(_ path: String) -> String {
        let value = path.lowercased()
        let data = "/system/volumes/data"
        if value.hasPrefix(data + "/") { return String(value.dropFirst(data.count)) }
        if value.hasPrefix("/private/var/") || value.hasPrefix("/private/tmp/") { return String(value.dropFirst(8)) }
        return value
    }

    func allows(_ file: URL) -> Bool {
        guard file.isFileURL, file.path.hasPrefix("/"), !file.path.utf8.contains(0) else { return false }
        if roots.isEmpty { return true }
        guard !roots.contains("/") else { return false }
        var current = ""
        var pending = Array(file.path.split(separator:"/").reversed())
        var buffer = [CChar](repeating:0,count:Int(MAXPATHLEN)+1)
        var depth = 0
        while let part = pending.popLast() {
            if part == "." { continue }
            if part == ".." {
                if let end = current.lastIndex(of:"/") { current.removeSubrange(end...) }
                continue
            }
            let next = current + "/" + part
            guard !roots.contains(Self.key(next)) else { return false }
            let n = readlink(next, &buffer, Int(MAXPATHLEN))
            if n < 0 {
                guard errno == EINVAL || errno == ENOENT || errno == ENOTDIR else { return false }
                current = next
                continue
            }
            depth += 1
            guard depth <= 32, n > 0, n < MAXPATHLEN else { return false }
            buffer[n] = 0
            guard let target = buffer.withUnsafeBufferPointer({ String(validatingCString:$0.baseAddress!) }) else { return false }
            if target.hasPrefix("/") { current = "" }
            pending.append(contentsOf:target.split(separator:"/").reversed())
        }
        return true
    }
}
