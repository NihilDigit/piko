@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.piko.ui.ios

import dev.piko.shared.media.player.PlaybackTarget
import dev.piko.shared.media.proxy.PikoMediaProxy
import dev.piko.shared.media.proxy.ProxyByteSource
import dev.piko.shared.media.proxy.ProxyReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.UIKit.UIView
import kotlin.io.encoding.Base64
import kotlin.math.abs

/** Simulator smoke test entry point, invoked only by the debug Swift host with an explicit flag. */
interface IosVlcProbeResult {
    fun finished(error: String?)
}

object IosVlcPlaybackProbe {
    fun start(host: UIView, path: String, bytesBase64: String, result: IosVlcProbeResult) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                val bytes = Base64.decode(bytesBase64.filterNot { it.isWhitespace() })
                exercise(host, PlaybackTarget.LocalFile(path), "local")
                val proxy = PikoMediaProxy()
                try {
                    val stream = proxy.register(FixtureSource(bytes), "smoke.mkv")
                    try {
                        exercise(host, PlaybackTarget.Url(stream.url), "proxy")
                    } finally {
                        stream.close()
                    }
                } finally {
                    proxy.close()
                }
                result.finished(null)
            } catch (t: Throwable) {
                result.finished(t.message ?: "Unknown VLC smoke test failure")
            }
        }
    }

    private suspend fun exercise(host: UIView, target: PlaybackTarget, label: String) {
        val backend = IosPlaybackBackend(fileNameProvider = { "smoke.mkv" })
        var surface: UIView? = null
        try {
            backend.open(target, 1_000L, true, emptyList())
            expect("$label: VLC selected") { backend.usingVlc }
            surface = checkNotNull(backend.vlcSurface)
            surface.setFrame(host.bounds)
            host.addSubview(surface)
            expect("$label: decoded video, duration, initial resume") {
                backend.usingVlc && !backend.isBuffering && backend.videoAspect != null &&
                    backend.durationMillis >= 11_000L && backend.positionMillis in 1_000L..4_000L
            }
            val start = backend.positionMillis
            expect("$label: clock advances") { backend.positionMillis >= start + 300L }
            backend.pause()
            delay(500)
            val pausedAt = backend.positionMillis
            delay(600)
            check(!backend.isPlaying && abs(backend.positionMillis - pausedAt) <= 400L) { "$label: pause did not hold clock" }
            backend.seekTo(7_000L)
            expect("$label: paused forward seek") {
                !backend.isBuffering && !backend.isPlaying && abs(backend.positionMillis - 7_000L) <= 1250L
            }
            delay(600)
            val seekedAt = backend.positionMillis
            check(!backend.isPlaying && abs(seekedAt - 7_000L) <= 1_250L) { "$label: paused seek drifted" }
            backend.play()
            expect("$label: resume advances") { backend.isPlaying && backend.positionMillis >= seekedAt + 300L }
            backend.seekTo(3_000L)
            expect("$label: backward seek") {
                !backend.isBuffering && backend.positionMillis in 2_000L..4_500L
            }
            expect("$label: embedded tracks available") {
                backend.audioTracks.size >= 2 && backend.subtitleTracks.isNotEmpty()
            }
            val alternate = backend.audioTracks.first { it.id != backend.selectedAudioTrackId }.id
            backend.selectAudioTrack(alternate)
            expect("$label: alternate audio track") { backend.selectedAudioTrackId == alternate }
            val subtitle = backend.subtitleTracks.first().id
            backend.selectSubtitleTrack(subtitle)
            expect("$label: embedded subtitle selected") { backend.selectedSubtitleTrackId == subtitle }
            backend.selectSubtitleTrack(null)
            expect("$label: embedded subtitle disabled") { backend.selectedSubtitleTrackId == null }
            backend.stopAndAwaitIdle()
            check(!backend.usingVlc && !backend.isPlaying && backend.vlcSurface == null) { "$label: stop did not release decoder" }
            println("PIKO_VLC_SMOKE_CASE_PASS: $label")
        } finally {
            backend.release()
            surface?.removeFromSuperview()
        }
    }

    private suspend fun expect(phase: String, condition: () -> Boolean) {
        try {
            withTimeout(15_000L) {
                while (!condition()) delay(100)
            }
        } catch (t: kotlinx.coroutines.TimeoutCancellationException) {
            error("Timed out: $phase")
        }
    }

    private class FixtureSource(private val bytes: ByteArray) : ProxyByteSource {
        override val size: Long get() = bytes.size.toLong()
        override suspend fun openReader(): ProxyReader = object : ProxyReader {
            override var position: Long = 0L
                private set
            override suspend fun seekTo(position: Long) { this.position = position.coerceIn(0L, size) }
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = minOf(length, (size - position).toInt())
                if (count <= 0) return -1
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                position += count
                return count
            }
            override fun close() = Unit
        }
        override fun close() = Unit
    }
}
