import Foundation
import Testing
@testable import PocketEngine

struct FolderAccessTests {
    @Test func missingPolicyAndLinkedExclusions() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
        try fm.createDirectory(at:root,withIntermediateDirectories:true)
        defer { try? fm.removeItem(at:root) }
        let config = root.appendingPathComponent("Exclusions.json",isDirectory:false)
        let hidden = root.appendingPathComponent("Offline",isDirectory:true)
        let movie = hidden.appendingPathComponent("video.mp4",isDirectory:false)
        #expect(try FolderAccess(file:config).allows(movie))
        try fm.createDirectory(at:hidden,withIntermediateDirectories:true)
        try fm.createSymbolicLink(atPath:root.path+"/Alias",withDestinationPath:"Offline/no-such-file")
        try fm.createSymbolicLink(atPath:root.path+"/Other",withDestinationPath:"Alias")
        try fm.createSymbolicLink(atPath:root.path+"/Outside",withDestinationPath:"Offline/../Visible")
        try JSONEncoder().encode([hidden.path]).write(to:config)
        let rules = try FolderAccess(file:config)
        for name in ["OFFLINE", "Offline/child.mp4","Alias/movie.mp4","Other/child.jpg","Outside"] {
            #expect(!rules.allows(root.appendingPathComponent(name,isDirectory:false)))
        }
        #expect(!rules.allows(movie))
        #expect(!rules.allows(URL(string:"https://example.org/sample.mov")!))
        #expect(rules.allows(root.appendingPathComponent("Offline 2/child.mp4",isDirectory:false)))
        #expect(rules.allows(root.appendingPathComponent("Visible/child.mp4",isDirectory:false)))
        try JSONEncoder().encode(["../bad"]).write(to:config)
        #expect(throws:EngineError.self) { _ = try FolderAccess(file:config) }
        try JSONEncoder().encode([hidden.path+"/.."]).write(to:config)
        #expect(throws:EngineError.self) { _ = try FolderAccess(file:config) }
    }
}
