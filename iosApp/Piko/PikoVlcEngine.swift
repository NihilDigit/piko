import UIKit
import PikoKit

/// A platform-only adapter; Compose owns the existing controls and session.
final class PikoVlcFactory: NSObject, IosVlcFactory {
    func create(source: String, local: Bool) -> (any IosVlcEngine)? {
        dispatchPrecondition(condition: .onQueue(.main))
        let url: URL
        if local {
            guard FileManager.default.fileExists(atPath: source) else { return nil }
            url = URL(fileURLWithPath: source)
        } else {
            guard let parsed = URL(string: source),
                  (parsed.scheme == "http" && parsed.host == "127.0.0.1" && parsed.port != nil) ||
                  (parsed.scheme == "https" && !(parsed.host ?? "").isEmpty) else { return nil }
            url = parsed
        }
        return MainActor.assumeIsolated { PikoVlcEngine(url: url) }
    }
}

@MainActor
private final class PikoVlcEngine: NSObject, IosVlcEngine {
    let surface: UIView
    private let engine: VlcPlayback

    init(url: URL) {
        let drawable = UIView()
        drawable.backgroundColor = .black
        drawable.isUserInteractionEnabled = false
        surface = drawable
        engine = VlcPlayback(url: url, surface: drawable, options: ["--network-caching=1500"])
        super.init()
    }

    var state: String {
        switch engine.state {
        case .error: return "error"
        case .ended: return "ended"
        case .paused: return "paused"
        default: return engine.isPlaying ? "playing" : "opening"
        }
    }
    var positionMs: Int64 { Int64(engine.positionMs) }
    var durationMs: Int64 { Int64(engine.durationMs) }
    var aspect: Float {
        let size = engine.videoSize
        return size.height > 0 ? Float(size.width / size.height) : 0
    }
    var seekable: Bool { engine.isSeekable }
    var audioTracks: [IosVlcTrack] { engine.audioTracks.map { IosVlcTrack(id: $0.id, title: $0.title) } }
    var subtitleTracks: [IosVlcTrack] { engine.subtitleTracks.map { IosVlcTrack(id: $0.id, title: $0.title) } }
    var selectedAudio: Int32 { engine.selectedAudioTrack }
    var selectedSubtitle: Int32 { engine.selectedSubtitleTrack }
    func play() { engine.play() }
    func pause() { engine.pause() }
    func seek(positionMs: Int64) -> Bool { engine.seek(to: Int32(clamping: positionMs)) }
    func speed(value: Float) { engine.rate = value }
    func volume(value: Float) { engine.volume = value }
    func selectAudio(id: Int32) { engine.selectAudioTrack(id) }
    func selectSubtitle(id: Int32) { engine.selectSubtitleTrack(id) }
    func close() { engine.close() }
}
