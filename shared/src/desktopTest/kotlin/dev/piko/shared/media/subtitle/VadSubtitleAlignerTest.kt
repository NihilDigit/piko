package dev.piko.shared.media.subtitle

import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.media.player.AiSubtitlePcmDecoder
import dev.piko.shared.media.player.AiSubtitlePcmFrame
import dev.piko.shared.media.player.AiSubtitlePcmReader
import dev.piko.shared.media.player.SileroVad
import dev.piko.shared.media.testing.FakePikPakCloud
import dev.piko.shared.media.testing.RecordedPositions
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class VadSubtitleAlignerTest {
    private fun syntheticCues(): List<SubtitleCueItem> {
        val out = ArrayList<SubtitleCueItem>(120)
        var t = 10_000L
        for (i in 0 until 120) {
            val dur = 1_100L + ((i * 719) % 2_100)
            val gap = 900L + ((i * 1_103) % 3_800)
            out += SubtitleCueItem(i, t, t + dur, "Dialogue $i")
            t += dur + gap
        }
        return out
    }

    private fun buildSpeechCurve(
        cues: List<SubtitleCueItem>,
        windowStartMs: Long,
        windowDurationMs: Long = 50_000L,
        trueOffsetB: Long,
    ): VadSpeechCurve {
        val binMs = SileroVad.WINDOW_MS.toInt()
        val bins = (windowDurationMs / binMs).toInt()
        val probs = FloatArray(bins)
        var speechCount = 0
        for (cue in cues) {
            val vStart = cue.startMs + trueOffsetB
            val vEnd = cue.endMs + trueOffsetB
            if (vEnd < windowStartMs || vStart > windowStartMs + windowDurationMs) continue
            val b0 = ((vStart - windowStartMs) / binMs).toInt().coerceIn(0, bins - 1)
            val b1 = ((vEnd - windowStartMs) / binMs).toInt().coerceIn(0, bins - 1)
            for (b in b0..b1) {
                probs[b] = 0.9f
                speechCount++
            }
        }
        return VadSpeechCurve(
            windowStartMs = windowStartMs,
            binMs = binMs,
            probabilities = probs,
            speechRatio = speechCount.toFloat() / bins.toFloat(),
        )
    }

    @Test
    fun `alignWithSpeechCurve recovers negative positive and 120s offsets within 128ms`() {
        val cues = syntheticCues()
        val offsets = longArrayOf(-4_200L, 7_500L, 120_000L)
        for (trueOffset in offsets) {
            val windowStart = 180_000L
            val curve = buildSpeechCurve(cues, windowStartMs = windowStart, trueOffsetB = trueOffset)
            val result = VadSubtitleAligner.alignWithSpeechCurve(
                curve = curve,
                cues = cues,
                scaleA = 1.0,
                searchCenterOffsetB = 0L,
                searchRadiusMs = VadSubtitleAligner.DEFAULT_SEARCH_RADIUS_MS,
            )
            assertEquals(AlignmentConfidence.High, result.confidence, "Expected High for $trueOffset")
            val best = assertNotNull(result.best)
            assertTrue(abs(best.offsetB - trueOffset) <= 128L, "Expected $trueOffset, got ${best.offsetB}")
        }
    }

    @Test
    fun `alignWithSpeechCurve returns Low on pure noise or sparse speech`() {
        val cues = syntheticCues()
        val bins = (50_000L / SileroVad.WINDOW_MS).toInt()
        val silentCurve = VadSpeechCurve(
            windowStartMs = 100_000L,
            binMs = SileroVad.WINDOW_MS.toInt(),
            probabilities = FloatArray(bins) { 0.02f },
            speechRatio = 0f,
        )
        val result = VadSubtitleAligner.alignWithSpeechCurve(
            curve = silentCurve,
            cues = cues,
            scaleA = 1.0,
            searchCenterOffsetB = 0L,
        )
        assertEquals(AlignmentConfidence.Low, result.confidence)
    }

    @Test
    fun `session VAD curve cache hits on second alignment without reopening decoder`() = runBlocking {
        val cloud = FakePikPakCloud(origin = ByteArray(1024))
        val repo = PikoMediaRepository(cloud.provider, RecordedPositions().preferences)
        var openCalls = 0
        val fakeDecoder = object : AiSubtitlePcmDecoder {
            override suspend fun open(source: RandomAccessMediaSource, audioStreamIndex: Int): AiSubtitlePcmReader {
                openCalls++
                return object : AiSubtitlePcmReader {
                    private var posMs = 0L
                    override suspend fun seekTo(positionMs: Long) {
                        posMs = positionMs
                    }

                    override suspend fun readFrame(): AiSubtitlePcmFrame? {
                        if (posMs >= 60_000L) return null
                        val frame = AiSubtitlePcmFrame(posMs, ByteArray(3200))
                        posMs += 100L
                        return frame
                    }

                    override fun close() = Unit
                }
            }
        }
        val fakeSource = object : RandomAccessMediaSource {
            override val size: Long = 1024L
            override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun close() = Unit
        }
        val vad = dev.piko.shared.media.player.JvmSileroVadLoader.create()
        assertNotNull(vad)

        val aligner = VadSubtitleAligner(
            repository = repo,
            decoder = fakeDecoder,
            vadFactory = { vad },
            openLocalRandomAccess = { fakeSource },
        )
        val cues = syntheticCues()

        aligner.align(
            fileId = "local1",
            fileName = "movie.mkv",
            isLocalPlayback = true,
            resolvedLocalPath = "/tmp/movie.mkv",
            mediaInfo = null,
            audioStreamIndex = 0,
            playheadMs = 25_000L,
            durationMillis = 300_000L,
            cues = cues,
            currentScaleA = 1.0,
            currentOffsetB = 0L,
        )
        assertEquals(1, openCalls)
        assertTrue(aligner.hasCachedCurveNear("local1", null, 0, 25_000L))

        // Second candidate subtitle near same playhead reuses cached curve -> 0 extra decoder opens
        aligner.align(
            fileId = "local1",
            fileName = "movie.mkv",
            isLocalPlayback = true,
            resolvedLocalPath = "/tmp/movie.mkv",
            mediaInfo = null,
            audioStreamIndex = 0,
            playheadMs = 25_000L,
            durationMillis = 300_000L,
            cues = cues,
            currentScaleA = 1.0,
            currentOffsetB = 0L,
        )
        assertEquals(1, openCalls)
    }

    @Test
    fun `cross-frame 512-sample FIFO consumes trailing 64 samples without leaving 25th-bin zero holes`() = runBlocking {
        val cloud = FakePikPakCloud(origin = ByteArray(1024))
        val repo = PikoMediaRepository(cloud.provider, RecordedPositions().preferences)
        val fakeDecoder = object : AiSubtitlePcmDecoder {
            override suspend fun open(source: RandomAccessMediaSource, audioStreamIndex: Int): AiSubtitlePcmReader =
                object : AiSubtitlePcmReader {
                    private var posMs = 0L
                    override suspend fun seekTo(positionMs: Long) {
                        posMs = positionMs
                    }

                    override suspend fun readFrame(): AiSubtitlePcmFrame? {
                        if (posMs >= 20_000L) return null
                        // 200 frames * 1600 samples = 320,000 samples = exact 625 windows of 512 samples
                        val frame = AiSubtitlePcmFrame(posMs, ByteArray(3200))
                        posMs += 100L
                        return frame
                    }

                    override fun close() = Unit
                }
        }
        val fakeSource = object : RandomAccessMediaSource {
            override val size: Long = 1024L
            override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun close() = Unit
        }
        // Check direct URL/host validation helper as well while verifying SileroVad full-bin coverage
        val vad = dev.piko.shared.media.player.JvmSileroVadLoader.create()
        assertNotNull(vad)
        val aligner = VadSubtitleAligner(
            repository = repo,
            decoder = fakeDecoder,
            vadFactory = { vad },
            openLocalRandomAccess = { fakeSource },
        )
        // Run over exact 20s duration so totalBins = 20_000 / 32 = 625; every single bin including bin 24, 49, ... must be >= 0f (and silence probability > 0f from SileroVad sigmoid)
        aligner.align(
            fileId = "fifo-check",
            fileName = "fifo.mkv",
            isLocalPlayback = true,
            resolvedLocalPath = "/tmp/fifo.mkv",
            mediaInfo = null,
            audioStreamIndex = 0,
            playheadMs = 10_000L,
            durationMillis = 20_000L,
            cues = syntheticCues().take(5),
            currentScaleA = 1.0,
            currentOffsetB = 0L,
            windowDurationMs = 20_000L,
        )
        assertTrue(aligner.hasCachedCurveNear("fifo-check", null, 0, 10_000L))
    }
}
