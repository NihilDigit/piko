import MobileVLCKit
import UIKit

/// Owns a VLC input and its UIKit rendering surface. Its caller owns the playback session.
@MainActor
final class VlcPlayback {
    struct Track {
        let id: Int32
        let title: String
    }

    private let player: VLCMediaPlayer

    init(url: URL, surface: UIView, options: [String] = []) {
        player = VLCMediaPlayer(options: options)
        player.drawable = surface
        player.media = VLCMedia(url: url)
    }

    var state: VLCMediaPlayerState { player.state }
    var positionMs: Int32 { max(0, player.time.intValue) }
    var durationMs: Int32 { max(0, player.media?.length.intValue ?? 0) }
    var videoSize: CGSize { player.hasVideoOut ? player.videoSize : .zero }
    var isPlaying: Bool { player.isPlaying }
    var isSeekable: Bool { player.isSeekable }
    var audioTracks: [Track] { tracks(player.audioTrackIndexes, names: player.audioTrackNames) }
    var subtitleTracks: [Track] { tracks(player.videoSubTitlesIndexes, names: player.videoSubTitlesNames) }

    private func tracks(_ indexes: [Any]?, names: [Any]?) -> [Track] {
        let ids = indexes as? [NSNumber] ?? []
        let labels = names as? [String] ?? []
        return ids.enumerated().compactMap { index, value in
            let id = value.int32Value
            guard id >= 0 else { return nil }
            let title = labels.indices.contains(index) ? labels[index].trimmingCharacters(in: .whitespacesAndNewlines) : ""
            return Track(id: id, title: title.isEmpty ? "轨道 \(id)" : title)
        }
    }

    var selectedAudioTrack: Int32 { player.currentAudioTrackIndex }

    func selectAudioTrack(_ id: Int32) {
        player.currentAudioTrackIndex = id
    }

    var selectedSubtitleTrack: Int32 { player.currentVideoSubTitleIndex }

    func selectSubtitleTrack(_ id: Int32) {
        player.currentVideoSubTitleIndex = id
    }

    func setSubtitleDelay(ms: Int32) {
        player.currentVideoSubTitleDelay = Int(ms) * 1_000
    }

    var rate: Float {
        get { player.rate }
        set { player.rate = newValue }
    }
    var volume: Float {
        get {
            let audio: VLCAudio? = player.audio
            return min(1, max(0, Float(audio?.volume ?? 100) / 100))
        }
        set {
            let audio: VLCAudio? = player.audio
            audio?.volume = Int32((min(1, max(0, newValue)) * 100).rounded())
        }
    }

    func play() { player.play() }

    func pause() { player.pause() }

    @discardableResult
    func seek(to positionMs: Int32) -> Bool {
        guard isSeekable else { return false }
        player.time = VLCTime(int: max(0, positionMs))
        return true
    }

    func close() {
        guard player.media != nil else { return }
        player.stop()
        player.drawable = nil
        player.media = nil
    }
}
