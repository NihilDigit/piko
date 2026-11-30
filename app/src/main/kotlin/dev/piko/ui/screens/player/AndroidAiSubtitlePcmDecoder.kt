package dev.piko.ui.screens.player

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.media.player.AiSubtitlePcmDecoder
import dev.piko.shared.media.player.AiSubtitlePcmFrame
import dev.piko.shared.media.player.AiSubtitlePcmReader
import dev.piko.shared.media.player.AiSubtitlePcmResampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteOrder

/**
 * Android 端 AI 字幕音频解码器：
 * 优先经薄 JNI 桥 [AndroidFfmpegAudioBridge] 直调随 `libmpv` 打包的 FFmpeg 8（`libavformat.so` / `libavcodec.so` / `libavutil.so`），
 * 与桌面端同构，全格式（MP4/MKV/MPEG-TS/FLV/AVI + AAC/AC3/EAC3/DTS/Opus/FLAC）通吃且 TS 秒跳；
 * 仅在原生桥不可用时自动回退至系统 [MediaExtractor] + [MediaCodec]。
 */
internal class AndroidAiSubtitlePcmDecoder : AiSubtitlePcmDecoder {
    override suspend fun open(
        source: RandomAccessMediaSource,
        audioStreamIndex: Int,
    ): AiSubtitlePcmReader = withContext(Dispatchers.IO) {
        if (AndroidFfmpegAudioBridge.isLoaded) {
            val ffReader = runCatching { AndroidFfmpegPcmReader(source, audioStreamIndex) }
                .onFailure { PikoLog.w(TAG, "Android FFmpeg audio decoder failed, falling back to MediaExtractor", it) }
                .getOrNull()
            if (ffReader != null) return@withContext ffReader
        }
        AndroidMediaExtractorPcmReader(source, audioStreamIndex)
    }

    private companion object {
        const val TAG = "AiSubtitle"
    }
}

/**
 * 供 `app/src/main/cpp/piko_ffmpeg_audio.c` 回调的随机读适配器与 JNI 桥。
 */
internal object AndroidFfmpegAudioBridge {
    val isLoaded: Boolean = runCatching {
        System.loadLibrary("piko_ffmpeg_audio")
        true
    }.onFailure {
        PikoLog.w("AiSubtitle", "Failed to load libpiko_ffmpeg_audio.so", it)
    }.getOrDefault(false)

    class IoCallback(
        private val source: RandomAccessMediaSource,
        private val isClosed: () -> Boolean,
    ) {
        @Volatile
        private var lastError: Throwable? = null

        fun clearLastError() {
            lastError = null
        }

        fun consumeLastError(): Throwable? {
            val err = lastError
            lastError = null
            return err
        }

        @Suppress("unused") // invoked from piko_ffmpeg_audio.c via JNI
        fun readAt(position: Long, dst: ByteArray, maxBytes: Int): Int {
            if (isClosed()) return -1
            if (maxBytes <= 0 || position < 0L || position >= source.size) return 0
            return try {
                val n = runBlocking { source.readAt(position, dst, 0, maxBytes) }
                if (n <= 0) 0 else n
            } catch (t: Throwable) {
                if (isClosed()) return -1
                lastError = t
                PikoLog.w("AiSubtitle", "IoCallback.readAt error at pos=$position len=$maxBytes: ${t::class.simpleName}: ${t.message}")
                -2
            }
        }
    }

    external fun nativeOpen(
        callback: IoCallback,
        totalSize: Long,
        preferredAudioOrdinal: Int,
        outMeta: IntArray,
    ): Long

    external fun nativeSeekTo(handle: Long, positionMs: Long): Int

    external fun nativeDecodeNext(
        handle: Long,
        outMono: FloatArray,
        outFrameInfo: LongArray,
    ): Int

    external fun nativeClose(handle: Long)
}

private class AndroidFfmpegPcmReader(
    source: RandomAccessMediaSource,
    preferredAudioOrdinal: Int,
) : AiSubtitlePcmReader {

    private val mutex = Mutex()
    private val resampler = AiSubtitlePcmResampler()
    private val pendingFrames = ArrayDeque<AiSubtitlePcmFrame>()
    private val monoScratch = FloatArray(16_384)
    private val frameInfoOut = LongArray(2)
    private val callback: AndroidFfmpegAudioBridge.IoCallback

    private var handle: Long = 0L
    private val defaultSampleRate: Int
    private var dropBeforeMs: Long = 0L

    @Volatile
    private var closeRequested = false
    private var nativeClosed = false

    init {
        val meta = IntArray(2)
        callback = AndroidFfmpegAudioBridge.IoCallback(source) { closeRequested }
        val opened = AndroidFfmpegAudioBridge.nativeOpen(callback, source.size, preferredAudioOrdinal, meta)
        if (opened == 0L) {
            throw IOException("FFmpeg failed to open audio stream", callback.consumeLastError())
        }
        handle = opened
        defaultSampleRate = meta[0].takeIf { it in 8_000..384_000 } ?: 48_000
    }

    private fun closeNativeLocked() {
        if (nativeClosed) return
        nativeClosed = true
        val h = handle
        handle = 0L
        if (h != 0L) {
            runCatching { AndroidFfmpegAudioBridge.nativeClose(h) }
        }
    }

    override suspend fun seekTo(positionMs: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed || handle == 0L) return@withLock
                val targetMs = positionMs.coerceAtLeast(0L)
                pendingFrames.clear()
                resampler.reset()
                callback.clearLastError()
                val ret = AndroidFfmpegAudioBridge.nativeSeekTo(handle, targetMs)
                if (ret < 0) {
                    throw IOException("FFmpeg seekTo failed: code=$ret, targetMs=$targetMs", callback.consumeLastError())
                }
                dropBeforeMs = targetMs
            } finally {
                if (closeRequested) closeNativeLocked()
            }
        }
    }

    override suspend fun readFrame(): AiSubtitlePcmFrame? = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed || handle == 0L) return@withLock null
                var eof = false
                while (true) {
                    while (pendingFrames.isEmpty() && !eof) {
                        if (closeRequested || nativeClosed || handle == 0L) return@withLock null
                        val produced = AndroidFfmpegAudioBridge.nativeDecodeNext(handle, monoScratch, frameInfoOut)
                        if (produced == -2) {
                            if (closeRequested) return@withLock null
                            throw IOException("FFmpeg audio read failed", callback.consumeLastError())
                        }
                        if (produced < 0) {
                            eof = true
                            resampler.flush(pendingFrames)
                            break
                        }
                        if (produced > 0) {
                            val frameSr = frameInfoOut[1].toInt().takeIf { it in 8_000..384_000 } ?: defaultSampleRate
                            resampler.pushMonoFloat(
                                monoSamples = monoScratch,
                                sampleCount = produced,
                                inputSampleRate = frameSr,
                                ptsMs = frameInfoOut[0].coerceAtLeast(0L),
                                outFrames = pendingFrames,
                            )
                        }
                    }
                    val next = pendingFrames.removeFirstOrNull() ?: return@withLock null
                    if (dropBeforeMs > 0L && next.positionMs + 100L < dropBeforeMs) {
                        continue
                    }
                    dropBeforeMs = 0L
                    return@withLock next
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } finally {
                if (closeRequested) closeNativeLocked()
            }
        }
    }

    override fun close() {
        closeRequested = true
        if (mutex.tryLock()) {
            try {
                closeNativeLocked()
            } finally {
                mutex.unlock()
            }
        }
    }
}

private class AndroidMediaExtractorPcmReader(
    source: RandomAccessMediaSource,
    preferredAudioOrdinal: Int,
) : AiSubtitlePcmReader {

    private val mutex = Mutex()
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val bufferInfo = MediaCodec.BufferInfo()
    private val resampler = AiSubtitlePcmResampler()
    private val pendingFrames = ArrayDeque<AiSubtitlePcmFrame>()

    private var sampleRate: Int
    private var channels: Int
    private var pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var monoScratch = FloatArray(4096)
    private var dropBeforeMs = 0L
    private var inputEof = false
    private var outputEof = false
    @Volatile
    private var closeRequested = false
    private var nativeClosed = false

    private fun closeNativeLocked() {
        if (nativeClosed) return
        nativeClosed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
    }

    init {
        var openedCodec: MediaCodec? = null
        try {
            extractor.setDataSource(object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (closeRequested || position >= source.size) return -1
                    return runCatching {
                        runBlocking { source.readAt(position, buffer, offset, size) }
                    }.getOrElse { -1 }
                }

                override fun getSize(): Long = source.size

                override fun close() = Unit
            })
            val audioTracks = ArrayList<Pair<Int, MediaFormat>>()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTracks += i to fmt
                }
            }
            if (audioTracks.isEmpty()) error("No audio track found")
            val (trackIdx, format) = if (preferredAudioOrdinal in audioTracks.indices) {
                audioTracks[preferredAudioOrdinal]
            } else {
                audioTracks.first()
            }
            extractor.selectTrack(trackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Missing audio MIME")
            sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48_000
            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            openedCodec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            codec = openedCodec
        } catch (t: Throwable) {
            runCatching { openedCodec?.stop() }
            runCatching { openedCodec?.release() }
            runCatching { extractor.release() }
            throw t
        }
    }

    override suspend fun seekTo(positionMs: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed) return@withLock
                pendingFrames.clear()
                resampler.reset()
                inputEof = false
                outputEof = false
                extractor.seekTo(positionMs.coerceAtLeast(0L) * 1_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                codec.flush()
                dropBeforeMs = positionMs.coerceAtLeast(0L)
            } finally {
                if (closeRequested) closeNativeLocked()
            }
        }
    }

    override suspend fun readFrame(): AiSubtitlePcmFrame? = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed) return@withLock null
                while (true) {
                    while (pendingFrames.isEmpty() && !outputEof) {
                        if (!inputEof) {
                            val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                            if (inIdx >= 0) {
                                val inBuf = codec.getInputBuffer(inIdx)
                                val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEof = true
                                } else {
                                    val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                    extractor.advance()
                                }
                            }
                        }

                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                        when {
                            outIdx >= 0 -> {
                                try {
                                    if (bufferInfo.size > 0) {
                                        val outBuf = codec.getOutputBuffer(outIdx)
                                        if (outBuf != null) {
                                            outBuf.position(bufferInfo.offset)
                                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                            val slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
                                            val ch = channels.coerceAtLeast(1)
                                            val invCh = 1f / ch.toFloat()
                                            val isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                                            val bytesPerFrame = ch * (if (isFloat) 4 else 2)
                                            val frameCount = bufferInfo.size / bytesPerFrame
                                            if (frameCount > 0) {
                                                if (monoScratch.size < frameCount) monoScratch = FloatArray(frameCount)
                                                if (isFloat) {
                                                    val fb = slice.asFloatBuffer()
                                                    for (i in 0 until frameCount) {
                                                        var sum = 0f
                                                        for (c in 0 until ch) sum += fb.get()
                                                        monoScratch[i] = sum * invCh
                                                    }
                                                } else {
                                                    val sb = slice.asShortBuffer()
                                                    for (i in 0 until frameCount) {
                                                        var sum = 0f
                                                        for (c in 0 until ch) sum += sb.get().toFloat() / 32768f
                                                        monoScratch[i] = sum * invCh
                                                    }
                                                }
                                                resampler.pushMonoFloat(
                                                    monoSamples = monoScratch,
                                                    sampleCount = frameCount,
                                                    inputSampleRate = sampleRate,
                                                    ptsMs = (bufferInfo.presentationTimeUs / 1_000L).coerceAtLeast(0L),
                                                    outFrames = pendingFrames,
                                                )
                                            }
                                        }
                                    }
                                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        outputEof = true
                                        resampler.flush(pendingFrames)
                                    }
                                } finally {
                                    codec.releaseOutputBuffer(outIdx, false)
                                }
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val fmt = codec.outputFormat
                                if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                    }
                    val next = pendingFrames.removeFirstOrNull() ?: return@withLock null
                    if (dropBeforeMs > 0L && next.positionMs + 100L < dropBeforeMs) {
                        continue
                    }
                    dropBeforeMs = 0L
                    return@withLock next
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } finally {
                if (closeRequested) closeNativeLocked()
            }
        }
    }

    override fun close() {
        closeRequested = true
        if (mutex.tryLock()) {
            try {
                closeNativeLocked()
            } finally {
                mutex.unlock()
            }
        }
    }

    private companion object {
        const val DEQUEUE_TIMEOUT_US = 10_000L
    }
}
