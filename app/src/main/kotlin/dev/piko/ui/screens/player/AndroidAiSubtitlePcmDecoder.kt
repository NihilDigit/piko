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
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android 端 AI 字幕音频解码器：
 * - 对于无索引的 MPEG-TS 流（PikPak 服务端转码流），使用轻量 TS/ADTS 拆包 + 尾块 PTS 估算总时长直接按字节定位 + [MediaCodec]，
 *   规避系统 `MediaExtractor.seekTo()` 退化为从头顺序扫描数百 MB 导致的长时间卡死；
 * - 对于 MP4/MKV 等带索引容器，继续走系统 [MediaExtractor] + [MediaDataSource] + [MediaCodec]。
 */
internal class AndroidAiSubtitlePcmDecoder : AiSubtitlePcmDecoder {
    override suspend fun open(
        source: RandomAccessMediaSource,
        audioStreamIndex: Int,
    ): AiSubtitlePcmReader = withContext(Dispatchers.IO) {
        if (looksLikeMpegTs(source)) {
            val tsReader = runCatching { AndroidMpegTsAdtsPcmReader(source) }
                .onFailure { PikoLog.d(TAG, "MPEG-TS ADTS fast decoder unavailable, falling back to MediaExtractor: ${it.message}") }
                .getOrNull()
            if (tsReader != null) return@withContext tsReader
        }
        AndroidAiSubtitlePcmReader(source, audioStreamIndex)
    }

    private suspend fun looksLikeMpegTs(source: RandomAccessMediaSource): Boolean {
        val probeLen = minOf(source.size, 188L * 4L).toInt()
        if (probeLen < 188 * 3) return false
        val buf = ByteArray(probeLen)
        val n = runCatching { source.readAt(0L, buf, 0, probeLen) }.getOrDefault(0)
        if (n < 188 * 3) return false
        for (offset in 0 until minOf(188, n - 188 * 2)) {
            if (buf[offset] == 0x47.toByte() &&
                buf[offset + 188] == 0x47.toByte() &&
                buf[offset + 376] == 0x47.toByte()
            ) {
                return true
            }
        }
        return false
    }

    private companion object {
        const val TAG = "AiSubtitle"
    }
}

/**
 * 面向 PikPak 服务端 MPEG-TS 转码流的快速定位 ADTS AAC + [MediaCodec] 解码器。
 * 通过尾块 PTS 估算总时长直接按字节偏移跳转（带最多 2 次纠偏），避免系统 `MPEG2TSExtractor` 从头线性扫流。
 */
private class AndroidMpegTsAdtsPcmReader(
    private val source: RandomAccessMediaSource,
) : AiSubtitlePcmReader {

    private val mutex = Mutex()
    private val codec: MediaCodec
    private val bufferInfo = MediaCodec.BufferInfo()
    private val resampler = AiSubtitlePcmResampler()
    private val pendingFrames = ArrayDeque<AiSubtitlePcmFrame>()

    private var audioPid: Int = -1
    private var tsOffset: Long = 0L
    private var firstPtsMs: Long? = null
    private var estimatedDurationMs: Long? = null
    private var currentPtsMs: Long = 0L
    private var dropBeforeMs: Long = 0L
    private var eof = false

    private var sampleRate: Int
    private var channels: Int
    private var pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var monoScratch = FloatArray(4096)

    // 环形/线性 ADTS 字节缓冲，伴随 PES PTS 锚点（字节偏移 -> 相对毫秒）
    private var adtsBuf = ByteArray(65536)
    private var adtsReadPos = 0
    private var adtsWritePos = 0
    private val ptsMarks = ArrayDeque<Pair<Int, Long>>()

    @Volatile
    private var closeRequested = false
    private var nativeClosed = false

    init {
        var openedCodec: MediaCodec? = null
        try {
            // 读取流头寻找音频 PID 与首个合法 ADTS 头
            runBlocking { refillAdtsLocked(minBytes = 16_384) }
            val adtsHeader = findNextAdtsHeader() ?: error("No ADTS AAC frame found in MPEG-TS header")
            sampleRate = adtsHeader.sampleRate
            channels = adtsHeader.channels
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                val csd0 = ByteBuffer.wrap(
                    byteArrayOf(
                        ((adtsHeader.audioObjectType shl 3) or (adtsHeader.freqIndex ushr 1)).toByte(),
                        (((adtsHeader.freqIndex and 0x01) shl 7) or (adtsHeader.channelConfig shl 3)).toByte(),
                    ),
                )
                setByteBuffer("csd-0", csd0)
            }
            openedCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, 0)
                start()
            }
            codec = openedCodec
        } catch (t: Throwable) {
            runCatching { openedCodec?.stop() }
            runCatching { openedCodec?.release() }
            throw t
        }
    }

    private fun closeNativeLocked() {
        if (nativeClosed) return
        nativeClosed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    override suspend fun seekTo(positionMs: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed) return@withLock
                val targetMs = positionMs.coerceAtLeast(0L)
                pendingFrames.clear()
                resampler.reset()
                codec.flush()
                dropBeforeMs = targetMs

                if (targetMs <= 1_000L) {
                    resetStreamPositionLocked(0L, targetMs)
                    return@withLock
                }

                val durationMs = resolveEstimatedDurationMsLocked()
                var guessOffset = if (durationMs != null && durationMs > 1_000L) {
                    val ratio = (targetMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 0.98)
                    ((source.size * ratio).toLong() / 188L) * 188L
                } else {
                    0L
                }

                // 最多纠偏 2 次：保证落点位于目标时刻之前且尽量贴近目标（误差 < 8s）
                val basePts = firstPtsMs
                if (basePts != null && durationMs != null && durationMs > 1_000L) {
                    val bytesPerMs = source.size.toDouble() / durationMs.toDouble()
                    repeat(2) {
                        val landedMs = probeFirstPtsAtLocked(guessOffset, basePts) ?: return@repeat
                        val diffMs = landedMs - targetMs
                        if (diffMs in -8_000L..0L) return@repeat
                        // 若超前于目标（diffMs > 0），多回退 3 秒余量防止丢句首
                        val adjustMs = if (diffMs > 0L) -(diffMs + 3_000L) else -diffMs - 2_000L
                        val nextOffset = ((guessOffset + (adjustMs * bytesPerMs).toLong()).coerceIn(0L, (source.size - 188L).coerceAtLeast(0L)) / 188L) * 188L
                        if (nextOffset == guessOffset) return@repeat
                        guessOffset = nextOffset
                    }
                }
                resetStreamPositionLocked(guessOffset, targetMs)
            } finally {
                if (closeRequested) closeNativeLocked()
            }
        }
    }

    private fun resetStreamPositionLocked(offset: Long, targetMs: Long) {
        tsOffset = offset
        eof = false
        adtsReadPos = 0
        adtsWritePos = 0
        ptsMarks.clear()
        currentPtsMs = targetMs
    }

    override suspend fun readFrame(): AiSubtitlePcmFrame? = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (closeRequested || nativeClosed) return@withLock null
                var outputEof = false
                var inputEofSent = false
                while (true) {
                    while (pendingFrames.isEmpty() && !outputEof) {
                        if (closeRequested || nativeClosed) return@withLock null
                        if (!inputEofSent) {
                            if (availableAdtsBytes() < 8_192 && !eof) {
                                refillAdtsLocked(minBytes = 16_384)
                            }
                            val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                            if (inIdx >= 0) {
                                val inBuf = codec.getInputBuffer(inIdx)
                                val frame = consumeNextAdtsFrame()
                                if (frame != null && inBuf != null) {
                                    inBuf.clear()
                                    val copyLen = minOf(frame.payloadLength, inBuf.capacity())
                                    inBuf.put(adtsBuf, frame.payloadOffset, copyLen)
                                    val ptsUs = currentPtsMs * 1_000L
                                    currentPtsMs += ((1024L * 1_000L) / sampleRate.coerceAtLeast(8_000))
                                    codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                                } else if (eof) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEofSent = true
                                } else {
                                    // 本块未凑齐完整 ADTS 帧，退回输入缓冲并再拉一块 TS
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                                    refillAdtsLocked(minBytes = 16_384)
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

    private fun availableAdtsBytes(): Int = adtsWritePos - adtsReadPos

    private fun compactAdtsBuffer() {
        if (adtsReadPos == 0) return
        val remaining = adtsWritePos - adtsReadPos
        if (remaining > 0) {
            System.arraycopy(adtsBuf, adtsReadPos, adtsBuf, 0, remaining)
        }
        val shift = adtsReadPos
        adtsReadPos = 0
        adtsWritePos = remaining
        val updated = ArrayDeque<Pair<Int, Long>>(ptsMarks.size)
        for ((pos, pts) in ptsMarks) {
            val np = pos - shift
            if (np >= 0) updated.addLast(np to pts)
        }
        ptsMarks.clear()
        ptsMarks.addAll(updated)
    }

    private fun appendAdtsBytes(src: ByteArray, offset: Int, len: Int, ptsMs: Long?) {
        if (len <= 0) return
        if (adtsWritePos + len > adtsBuf.size) {
            compactAdtsBuffer()
            if (adtsWritePos + len > adtsBuf.size) {
                var newCap = adtsBuf.size * 2
                while (newCap < adtsWritePos + len) newCap *= 2
                adtsBuf = adtsBuf.copyOf(newCap)
            }
        }
        if (ptsMs != null) {
            ptsMarks.addLast(adtsWritePos to ptsMs)
        }
        System.arraycopy(src, offset, adtsBuf, adtsWritePos, len)
        adtsWritePos += len
    }

    private suspend fun refillAdtsLocked(minBytes: Int) {
        val readChunk = 188 * 256 // ~48 KiB
        val scratch = ByteArray(readChunk)
        var attempts = 0
        while (availableAdtsBytes() < minBytes && !eof && attempts < 24) {
            attempts++
            if (tsOffset >= source.size) {
                eof = true
                break
            }
            val toRead = minOf(readChunk.toLong(), source.size - tsOffset).toInt()
            if (toRead < 188) {
                eof = true
                break
            }
            val n = runCatching { source.readAt(tsOffset, scratch, 0, toRead) }.getOrDefault(-1)
            if (n < 188) {
                eof = true
                break
            }
            tsOffset += n
            var i = 0
            while (i + 188 <= n) {
                if (scratch[i] != 0x47.toByte()) {
                    i++
                    continue
                }
                val pusi = (scratch[i + 1].toInt() and 0x40) != 0
                val pid = ((scratch[i + 1].toInt() and 0x1F) shl 8) or (scratch[i + 2].toInt() and 0xFF)
                val afc = (scratch[i + 3].toInt() ushr 4) and 0x03
                var pos = i + 4
                if (afc == 2 || afc == 3) {
                    val adaptLen = scratch[pos].toInt() and 0xFF
                    pos += 1 + adaptLen
                }
                val end = i + 188
                if ((afc == 1 || afc == 3) && pos < end) {
                    if (pusi && pos + 9 <= end &&
                        scratch[pos] == 0x00.toByte() &&
                        scratch[pos + 1] == 0x00.toByte() &&
                        scratch[pos + 2] == 0x01.toByte()
                    ) {
                        val streamId = scratch[pos + 3].toInt() and 0xFF
                        if (streamId in 0xC0..0xDF) {
                            if (audioPid < 0) audioPid = pid
                            if (pid == audioPid) {
                                val ptsFlags = scratch[pos + 7].toInt() and 0x80
                                val hdrLen = scratch[pos + 8].toInt() and 0xFF
                                var relPts: Long? = null
                                if (ptsFlags != 0 && pos + 14 <= end) {
                                    val pts = parsePtsMs(scratch, pos + 9)
                                    val base = firstPtsMs ?: pts.also { firstPtsMs = it }
                                    relPts = (pts - base).coerceAtLeast(0L)
                                }
                                val payloadStart = pos + 9 + hdrLen
                                if (payloadStart < end) {
                                    appendAdtsBytes(scratch, payloadStart, end - payloadStart, relPts)
                                }
                            }
                        }
                    } else if (audioPid >= 0 && pid == audioPid) {
                        appendAdtsBytes(scratch, pos, end - pos, null)
                    }
                }
                i += 188
            }
        }
    }

    private suspend fun resolveEstimatedDurationMsLocked(): Long? {
        estimatedDurationMs?.let { return it }
        val basePts = firstPtsMs ?: return null
        if (source.size < 188L * 4L) return null
        val tailWindow = 188L * 512L
        val start = ((source.size - tailWindow).coerceAtLeast(0L) / 188L) * 188L
        val len = minOf(tailWindow, source.size - start).toInt()
        if (len < 188) return null
        val raw = ByteArray(len)
        val n = runCatching { source.readAt(start, raw, 0, len) }.getOrDefault(-1)
        if (n < 188) return null
        var lastPts: Long? = null
        var i = 0
        while (i + 188 <= n) {
            if (raw[i] != 0x47.toByte()) {
                i++
                continue
            }
            val pusi = (raw[i + 1].toInt() and 0x40) != 0
            val afc = (raw[i + 3].toInt() ushr 4) and 0x03
            var pos = i + 4
            if (afc == 2 || afc == 3) {
                pos += 1 + (raw[pos].toInt() and 0xFF)
            }
            val end = i + 188
            if (pusi && (afc == 1 || afc == 3) && pos + 14 <= end &&
                raw[pos] == 0x00.toByte() && raw[pos + 1] == 0x00.toByte() && raw[pos + 2] == 0x01.toByte() &&
                (raw[pos + 7].toInt() and 0x80) != 0
            ) {
                val pts = parsePtsMs(raw, pos + 9)
                if (pts >= basePts) lastPts = pts
            }
            i += 188
        }
        val endPts = lastPts ?: return null
        val duration = endPts - basePts
        if (duration <= 1_000L) return null
        estimatedDurationMs = duration
        return duration
    }

    private suspend fun probeFirstPtsAtLocked(offset: Long, basePts: Long): Long? {
        val len = minOf(188L * 256L, source.size - offset).toInt()
        if (len < 188) return null
        val raw = ByteArray(len)
        val n = runCatching { source.readAt(offset, raw, 0, len) }.getOrDefault(-1)
        if (n < 188) return null
        var i = 0
        while (i + 188 <= n) {
            if (raw[i] != 0x47.toByte()) {
                i++
                continue
            }
            val pusi = (raw[i + 1].toInt() and 0x40) != 0
            val pid = ((raw[i + 1].toInt() and 0x1F) shl 8) or (raw[i + 2].toInt() and 0xFF)
            val afc = (raw[i + 3].toInt() ushr 4) and 0x03
            var pos = i + 4
            if (afc == 2 || afc == 3) {
                pos += 1 + (raw[pos].toInt() and 0xFF)
            }
            val end = i + 188
            if (pusi && (afc == 1 || afc == 3) && pos + 14 <= end &&
                raw[pos] == 0x00.toByte() && raw[pos + 1] == 0x00.toByte() && raw[pos + 2] == 0x01.toByte() &&
                (raw[pos + 7].toInt() and 0x80) != 0
            ) {
                val streamId = raw[pos + 3].toInt() and 0xFF
                if ((audioPid >= 0 && pid == audioPid) || streamId in 0xC0..0xDF) {
                    return (parsePtsMs(raw, pos + 9) - basePts).coerceAtLeast(0L)
                }
            }
            i += 188
        }
        return null
    }

    private data class AdtsHeaderInfo(
        val audioObjectType: Int,
        val freqIndex: Int,
        val sampleRate: Int,
        val channelConfig: Int,
        val channels: Int,
    )

    private data class AdtsFrameSlice(
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    private fun findNextAdtsHeader(): AdtsHeaderInfo? {
        var pos = adtsReadPos
        while (pos + 7 <= adtsWritePos) {
            if ((adtsBuf[pos].toInt() and 0xFF) == 0xFF && (adtsBuf[pos + 1].toInt() and 0xF0) == 0xF0) {
                val profile = (adtsBuf[pos + 2].toInt() ushr 6) and 0x03
                val freqIdx = (adtsBuf[pos + 2].toInt() ushr 2) and 0x0F
                val chanCfg = ((adtsBuf[pos + 2].toInt() and 0x01) shl 2) or ((adtsBuf[pos + 3].toInt() ushr 6) and 0x03)
                val frameLen = ((adtsBuf[pos + 3].toInt() and 0x03) shl 11) or
                    ((adtsBuf[pos + 4].toInt() and 0xFF) shl 3) or
                    ((adtsBuf[pos + 5].toInt() and 0xE0) ushr 5)
                if (freqIdx in ADTS_SAMPLE_RATES.indices && frameLen >= 7) {
                    val ch = if (chanCfg in 1..6) chanCfg else if (chanCfg == 7) 8 else 2
                    return AdtsHeaderInfo(
                        audioObjectType = profile + 1,
                        freqIndex = freqIdx,
                        sampleRate = ADTS_SAMPLE_RATES[freqIdx],
                        channelConfig = chanCfg.coerceIn(1, 7),
                        channels = ch,
                    )
                }
            }
            pos++
        }
        return null
    }

    private fun consumeNextAdtsFrame(): AdtsFrameSlice? {
        while (adtsReadPos + 7 <= adtsWritePos) {
            if ((adtsBuf[adtsReadPos].toInt() and 0xFF) == 0xFF &&
                (adtsBuf[adtsReadPos + 1].toInt() and 0xF0) == 0xF0
            ) {
                val protectionAbsent = (adtsBuf[adtsReadPos + 1].toInt() and 0x01) != 0
                val headerLen = if (protectionAbsent) 7 else 9
                val frameLen = ((adtsBuf[adtsReadPos + 3].toInt() and 0x03) shl 11) or
                    ((adtsBuf[adtsReadPos + 4].toInt() and 0xFF) shl 3) or
                    ((adtsBuf[adtsReadPos + 5].toInt() and 0xE0) ushr 5)
                if (frameLen < headerLen || frameLen > 16_384) {
                    adtsReadPos++
                    continue
                }
                if (adtsReadPos + frameLen > adtsWritePos) {
                    return null
                }
                // 若当前帧越过 PES PTS 锚点，更新精准时间戳
                while (ptsMarks.isNotEmpty() && ptsMarks.first().first <= adtsReadPos) {
                    currentPtsMs = ptsMarks.removeFirst().second
                }
                val payloadOffset = adtsReadPos + headerLen
                val payloadLength = frameLen - headerLen
                adtsReadPos += frameLen
                return AdtsFrameSlice(payloadOffset, payloadLength)
            }
            adtsReadPos++
        }
        return null
    }

    private fun parsePtsMs(bytes: ByteArray, offset: Int): Long {
        val p0 = ((bytes[offset].toLong() ushr 1) and 0x07L) shl 30
        val p1 = (bytes[offset + 1].toLong() and 0xFFL) shl 22
        val p2 = ((bytes[offset + 2].toLong() ushr 1) and 0x7FL) shl 15
        val p3 = (bytes[offset + 3].toLong() and 0xFFL) shl 7
        val p4 = (bytes[offset + 4].toLong() ushr 1) and 0x7FL
        return (p0 or p1 or p2 or p3 or p4) / 90L
    }

    private companion object {
        const val DEQUEUE_TIMEOUT_US = 10_000L
        val ADTS_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )
    }
}

private class AndroidAiSubtitlePcmReader(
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
