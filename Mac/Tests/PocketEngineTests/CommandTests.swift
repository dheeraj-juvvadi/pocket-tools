import Darwin
import Foundation
import Testing
@testable import PocketEngine

struct CommandTests {
    @Test func boundedOutputStopsAProducer() async {
        let job = Command(executable: URL(fileURLWithPath: "/usr/bin/yes"), arguments: ["abc"], timeout: 3, limit: 1_024)
        await #expect(throws: EngineError.tooLarge) { try await job.run() }
    }

    @Test func startupAndChildFailuresAreDifferent() async {
        let absent = Command(executable: URL(fileURLWithPath: "/missing/tool"), arguments: [])
        await #expect(throws: EngineError.launchFailed) { try await absent.run() }
        let failing = Command(executable: URL(fileURLWithPath: "/usr/bin/false"), arguments: [], fallback: .transfer)
        await #expect(throws: EngineError.transfer) { try await failing.run() }
    }

    @Test func deadlineReapsChild() async {
        let sleep = Command(executable: URL(fileURLWithPath: "/bin/sleep"), arguments: ["8"], timeout: 0.1)
        let start = ContinuousClock.now
        await #expect(throws: EngineError.timedOut) { try await sleep.run() }
        #expect(start.duration(to: .now) < .seconds(2))
    }

    @Test func cancelBeforeOrAfterLaunch() async throws {
        for delay in [0, 60] {
            let job = Command(executable: URL(fileURLWithPath: "/bin/sleep"), arguments: ["8"])
            let task = Task { try await job.run() }
            try await Task.sleep(for: .milliseconds(delay))
            let start = ContinuousClock.now
            task.cancel()
            await #expect(throws: CancellationError.self) { try await task.value }
            #expect(start.duration(to: .now) < .seconds(2))
        }
    }

    @Test func drainsBothPipesWithoutLosingTheEndOfTheDocument() async throws {
        let script = """
            i=0
            while [ "$i" -lt 128 ]; do
                printf '%08192d' 2 >&2
                printf '%08192d' 1
                i=$((i+1))
            done
            printf END
            """
        let job = Command(executable: URL(fileURLWithPath: "/bin/sh"),
                          arguments: ["-c", script], timeout: 5)
        let result = try await job.run()
        #expect(result.count == 1_048_579)
        #expect(result.suffix(3) == Data("END".utf8))
    }

    @Test func boundsIncompleteProgressLines() async {
        let (_, sink) = AsyncStream<String>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let job = Command(executable: URL(fileURLWithPath: "/bin/dd"),
                          arguments: ["if=/dev/zero", "bs=250000", "count=1"],
                          timeout: 4, lines: sink)
        await #expect(throws: EngineError.tooLarge) { try await job.run() }
    }

    @Test(arguments: [65_536, 65_537])
    func boundsCompleteProgressLines(_ length: Int) async throws {
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let file = folder.url.appendingPathComponent("progress")
        let bytes = Data("S|".utf8) + Data(repeating: 65, count: length - 2) + Data([10])
        try bytes.write(to: file)
        let (_, sink) = AsyncStream<String>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let job = Command(executable: URL(fileURLWithPath: "/bin/cat"), arguments: [file.path],
                          timeout: 4, lines: sink)
        if length > 65_536 {
            await #expect(throws: EngineError.tooLarge) { try await job.run() }
        } else {
            let result = try await job.run()
            #expect(result == bytes)
        }
    }

    @Test func cancellingADownloadCleansItsPrivateFolderAndStopsHelpers() async throws {
        let folder = try TestFolder()
        defer { withExtendedLifetime(folder) {} }
        let tool = folder.url.appendingPathComponent("yt-dlp")
        let script = #"""
        #!/usr/bin/python3
        import pathlib, signal, subprocess, sys, time
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        helper = subprocess.Popen(["/bin/sleep", "6"])
        pathlib.Path("../helper.pid").write_text(str(helper.pid))
        pathlib.Path("media.mp4.part").write_bytes(b"partial")
        print("P|downloading|0|42|100|NA|7|8", flush=True)
        time.sleep(6)
        """#
        try script.write(to: tool, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: tool.path)
        let engine = Downloader(directories: [folder.url])
        let document = Data(#"{"id":"v1","formats":[{"format_id":"0","ext":"mp4"}]}"#.utf8)
        let media = try MetadataDocument.parse(document, page: Downloader.validatedURL("https://example.org/"), hasFFmpeg: false)
        let item = try #require(media.items.first)
        let choice = try #require(item.qualities.first)
        let (updates, continuation) = AsyncStream<TransferProgress>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let task = Task {
            defer { continuation.finish() }
            return try await engine.download(item, quality: choice, to: folder.url) { progress in
                continuation.yield(progress)
            }
        }
        var iterator = updates.makeAsyncIterator()
        let first = await iterator.next()
        #expect(first?.downloadedBytes == 42)
        let start = ContinuousClock.now
        task.cancel()
        await #expect(throws: CancellationError.self) { try await task.value }
        #expect(start.duration(to: .now) < .seconds(3))
        let files = try FileManager.default.contentsOfDirectory(atPath: folder.url.path)
        #expect(Set(files) == ["yt-dlp", "helper.pid"])
        let pid = try #require(Int32(String(contentsOf: folder.url.appendingPathComponent("helper.pid"), encoding: .utf8)))
        // macOS may briefly retain the killed helper as a zombie before reaping it.
        for _ in 0..<10 where kill(pid, 0) == 0 { try await Task.sleep(for: .milliseconds(30)) }
        #expect(kill(pid, 0) != 0)
    }
}

struct TransferProgressTests {
    @Test func sumsBothTracksAndNeverRestartsProgress() throws {
        var tracker = ProgressTracker(FormatPlan(trackIDs: ["v", "a"], sizes: [900, 100], extractAudio: false))
        let midEvent = tracker.consume("P|downloading|v|450|900|NA|225|2")
        let mid = try #require(midEvent)
        #expect(mid.totalBytes == 1_000)
        #expect(mid.fraction == 0.45)
        #expect(mid.eta.map { abs($0 - 550 / 225.0) < 0.001 } == true)
        let firstEvent = tracker.consume("P|finished|v|900|900|NA|200|0")
        let first = try #require(firstEvent)
        #expect(first.fraction == 0.9)
        let nextEvent = tracker.consume("P|downloading|a|20|100|NA|40|2")
        let next = try #require(nextEvent)
        #expect(next.downloadedBytes == 920)
        #expect(next.fraction == 0.92)
        #expect(tracker.consume("P|finished|a|100|100|NA|NA|NA")?.fraction == 1)
        #expect(tracker.consume("X|started|Merger")?.stage == .processing)
        #expect(tracker.consume("X|finished|Merger") == nil)
        #expect(tracker.consume("P|finished|v|900|900|NA|200|0") == nil)
    }

    @Test func unknownSizesRemainIndeterminateAndInvalidNumbersAreIgnored() throws {
        var tracker = ProgressTracker(FormatPlan(trackIDs: ["x"], sizes: [nil], extractAudio: false))
        #expect(tracker.consume("P|downloading|unknown|40|100|NA|30|2") == nil)
        #expect(tracker.consume("bad line") == nil)
        let updateEvent = tracker.consume("P|downloading|x|4096|NA|NaN|inf|1e400")
        let update = try #require(updateEvent)
        #expect(update.fraction == nil)
        #expect(update.totalBytes == nil)
        #expect(update.bytesPerSecond == nil)
        #expect(update.eta == nil)
        #expect(tracker.consume("P|downloading|x|5000|NA|10000|100|50")?.fraction == 0.5)
        #expect(tracker.consume("P|downloading|x|6000|NA|20000|100|140")?.fraction == 0.5)
    }
}
