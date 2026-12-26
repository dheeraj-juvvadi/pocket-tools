import Darwin
import Foundation

/// A one-shot child process. All mutable state below lives on a private serial
/// queue. Neither a Swift executor thread nor the main run loop waits for I/O.
package final class Command: @unchecked Sendable {
    private let queue = DispatchQueue(label: "PocketEngine.command", qos: .userInitiated)
    private let executable: URL
    private let arguments: [String]
    private let directory: URL?
    private let deadline: TimeInterval?
    private let limit: Int
    private let fallback: EngineError
    private let lines: AsyncStream<String>.Continuation?

    private let process = Process()
    private var continuation: CheckedContinuation<Data, Error>?
    private var sources: [Int32: DispatchSourceRead] = [:]
    private var stdout = Data()
    private var stderr = Data()
    private var incomplete = [Int32: Data]()
    private static let maximumLineBytes = 65_536
    private var stopped: Error?
    private var status: Int32?
    private var group: pid_t?

    package init(executable: URL, arguments: [String], directory: URL? = nil, timeout: TimeInterval? = nil,
         limit: Int = 24 * 1_024 * 1_024, fallback: EngineError = .metadata,
         lines: AsyncStream<String>.Continuation? = nil) {
        self.executable = executable
        self.arguments = arguments
        self.directory = directory
        self.deadline = timeout
        self.limit = limit
        self.fallback = fallback
        self.lines = lines
    }

    package func run() async throws -> Data {
        defer { lines?.finish() }
        try Task.checkCancellation()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                queue.async { self.start(continuation) }
            }
        } onCancel: {
            self.queue.async { self.stop(CancellationError()) }
        }
    }

    private func start(_ continuation: CheckedContinuation<Data, Error>) {
        if let stopped {
            continuation.resume(throwing: stopped)
            return
        }
        self.continuation = continuation
        let output = Pipe()
        let errors = Pipe()
        process.executableURL = executable
        process.arguments = arguments
        process.currentDirectoryURL = directory
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = output
        process.standardError = errors
        // Finder-launched applications don't inherit the user's shell PATH.
        // Keep ambient tokens and scripting/plugin settings out of child processes.
        process.environment = [
            "PATH": "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME": FileManager.default.homeDirectoryForCurrentUser.path,
            "TMPDIR": FileManager.default.temporaryDirectory.path,
            "LANG": "en_US.UTF-8",
            "PYTHONNOUSERSITE": "1"
        ]
        process.terminationHandler = { child in
            let status = child.terminationStatus
            self.queue.async { self.terminated(with: status) }
        }
        do {
            try process.run()
        } catch {
            process.terminationHandler = nil
            self.continuation = nil
            continuation.resume(throwing: EngineError.launchFailed)
            return
        }
        let pid = process.processIdentifier
        if pid > 1, getpgid(pid) == pid, pid != getpgrp() { group = pid }
        observe(output.fileHandleForReading, isError: false)
        observe(errors.fileHandleForReading, isError: true)
        if let deadline {
            queue.asyncAfter(deadline: .now() + deadline) { [weak self] in
                guard let self, self.continuation != nil else { return }
                self.stop(EngineError.timedOut)
            }
        }
    }

    private func observe(_ handle: FileHandle, isError: Bool) {
        let fd = handle.fileDescriptor
        let flags = fcntl(fd, F_GETFL)
        guard flags != -1, fcntl(fd, F_SETFL, flags | O_NONBLOCK) != -1 else {
            try? handle.close()
            stop(fallback)
            return
        }
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        source.setEventHandler { self.read(fd, isError: isError) }
        source.setCancelHandler { try? handle.close() }
        sources[fd] = source
        source.resume()
    }

    private func read(_ fd: Int32, isError: Bool) {
        guard sources[fd] != nil else { return }
        // Dispatch issues a read event when there is data or EOF. One bounded
        // read per event gives cancellation and the other pipe time to run.
        var data = Data(count: 32_768)
        let count = data.withUnsafeMutableBytes { Darwin.read(fd, $0.baseAddress, $0.count) }
        if count < 0 && (errno == EAGAIN || errno == EINTR) { return }
        if count <= 0 {
            if count < 0 { stop(fallback) }
            if let remainder = incomplete.removeValue(forKey: fd), !remainder.isEmpty {
                record(remainder, isError: isError)
            }
            sources.removeValue(forKey: fd)?.cancel()
            finishIfReady()
            return
        }
        if stopped != nil { return }
        data.count = count
        if lines != nil {
            var buffer = incomplete.removeValue(forKey: fd) ?? Data()
            buffer.append(data)
            while let newline = buffer.firstIndex(of: 10) {
                guard newline - buffer.startIndex <= Self.maximumLineBytes else {
                    stop(EngineError.tooLarge)
                    return
                }
                record(buffer[..<newline], isError: isError)
                buffer.removeSubrange(...newline)
            }
            if buffer.count > Self.maximumLineBytes { stop(EngineError.tooLarge) }
            else { incomplete[fd] = buffer }
        } else if isError {
            appendDiagnostic(data)
        } else {
            appendOutput(data)
        }
    }

    private func record(_ data: Data, isError: Bool) {
        let line = String(decoding: data, as: UTF8.self).trimmingCharacters(in: .newlines)
        if line.hasPrefix("P|") || line.hasPrefix("X|") {
            lines?.yield(line)
        } else if isError {
            appendDiagnostic(data)
        } else if line.hasPrefix("S|") || line.hasPrefix("I|") {
            appendOutput(data)
            appendOutput(Data([10]))
        }
    }

    private func appendOutput(_ data: Data) {
        guard stdout.count + data.count <= limit else {
            stop(EngineError.tooLarge)
            return
        }
        stdout.append(data)
    }

    private func appendDiagnostic(_ data: Data) {
        stderr.append(data)
        if stderr.count > 16_384 { stderr = Data(stderr.suffix(16_384)) }
    }

    private func signal(_ signal: Int32) {
        // Process launches children in their own process group on macOS. Include
        // FFmpeg in cancellation, without ever signaling the app's process group.
        if let group, group > 1, group != getpgrp() {
            _ = kill(-group, signal)
        } else if status == nil, process.isRunning, process.processIdentifier > 1 {
            _ = kill(process.processIdentifier, signal)
        }
    }

    private func stop(_ reason: Error) {
        guard stopped == nil else { return }
        stopped = reason
        guard continuation != nil else { return }
        signal(SIGTERM)
        queue.asyncAfter(deadline: .now() + 0.75) { [weak self] in
            guard let self, self.continuation != nil else { return }
            self.signal(SIGKILL)
        }
    }

    private func terminated(with status: Int32) {
        self.status = status
        finishIfReady()
        if continuation != nil {
            // A helper that inherited a pipe must not keep the task alive forever.
            queue.asyncAfter(deadline: .now() + 2) { [weak self] in
                guard let self, self.continuation != nil else { return }
                self.stop(self.fallback)
                for source in self.sources.values { source.cancel() }
                self.sources.removeAll()
                self.finishIfReady()
            }
        }
    }

    private func finishIfReady() {
        guard let continuation, let status, sources.isEmpty else { return }
        self.continuation = nil
        process.terminationHandler = nil
        if let stopped {
            continuation.resume(throwing: stopped)
        } else if status != 0 {
            continuation.resume(throwing: EngineError.classify(String(decoding: stderr, as: UTF8.self), fallback: fallback))
        } else {
            continuation.resume(returning: stdout)
        }
    }
}
