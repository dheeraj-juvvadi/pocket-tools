import AVFAudio
import Foundation

enum CompletionSound: String, CaseIterable {
    case quiet = "Off", pop = "Pop", shuffle = "Mix"
    case pip = "Pip", cherry = "Cherry", iris = "Iris", fig = "Fig", peach = "Peach"
    case mango = "Mango", plum = "Plum", buzz = "Buzz", sol = "Sol"

    static var voices: [Self] { allCases.filter { ![.quiet, .shuffle, .pop].contains($0) } }

    func next(excluding last: Self?) -> Self {
        if self != .shuffle { return self }
        return Self.voices.filter { $0 != last }.randomElement() ?? .pip
    }

    var file: String? {
        switch self {
        case .quiet, .shuffle: nil
        case .pop: "pocket_pair"
        case .pip: "voice_pip_3"
        case .cherry: "voice_cherry_3"
        case .iris: "voice_iris_2"
        case .fig: "voice_fig_1"
        case .peach: "voice_peach_1"
        case .mango: "voice_mango_1"
        case .plum: "voice_plum_3"
        case .buzz: "voice_buzz_3"
        case .sol: "voice_sol_1"
        }
    }

    var url: URL? {
        guard let file else { return nil }
        if let bundled = Bundle.main.url(forResource: file, withExtension: "m4a", subdirectory: "Voices") {
            return bundled
        }
        #if DEBUG
        let package = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        return package.appendingPathComponent("Resources/Voices/\(file).m4a")
        #else
        return nil
        #endif
    }
}

/// A batch finishing in quick succession should only make one sound.
@MainActor
final class CompletionPlayer {
    private var player: AVAudioPlayer?
    private var lastVoice: CompletionSound?
    private var lastCompletion = -Double.infinity

    func stop() {
        player?.stop()
        player = nil
    }

    @discardableResult
    func play(_ selection: CompletionSound, preview: Bool = false) -> Bool {
        guard selection != .quiet else { stop(); return true }
        let now = ProcessInfo.processInfo.systemUptime
        if !preview && now - lastCompletion < 3 { return true }
        let voice = selection.next(excluding: lastVoice)
        guard let url = voice.url, let audio = try? AVAudioPlayer(contentsOf: url) else { return false }
        stop()
        audio.volume = selection == .pop ? 0.42 : 0.55
        guard audio.play() else { return false }
        player = audio
        lastVoice = voice
        lastCompletion = now
        return true
    }
}
