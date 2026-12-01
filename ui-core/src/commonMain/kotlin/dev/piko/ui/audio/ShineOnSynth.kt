package dev.piko.ui.audio

import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.withPikoLock
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

private val synthCacheLock = PikoLock()
private val synthCache = LinkedHashMap<Long, ByteArray>()
private const val MAX_SYNTH_CACHE_ENTRIES = 24

/**
 * 带线程安全内存缓存的 [synthesizeShineOnTonePcm16]，避免在重复点击四音符时重复执行十万级浮点合成。
 */
fun synthesizeShineOnTonePcm16Cached(
    frequencyHz: Float,
    durationMs: Int = 2200,
    sampleRate: Int = 44100,
): ByteArray {
    val freqKey = (frequencyHz * 100f).roundToInt().toLong() and 0xFFFF_FFFFL
    val durKey = durationMs.coerceIn(200, 4000).toLong() and 0xFFFFL
    val srKey = (sampleRate / 100).toLong() and 0xFFFFL
    val key = (freqKey shl 32) or (durKey shl 16) or srKey
    withPikoLock(synthCacheLock) {
        synthCache[key]?.let { return it }
    }
    val generated = synthesizeShineOnTonePcm16(frequencyHz, durationMs, sampleRate)
    return withPikoLock(synthCacheLock) {
        synthCache[key]?.let { return@withPikoLock it }
        if (synthCache.size >= MAX_SYNTH_CACHE_ENTRIES) {
            val oldest = synthCache.keys.firstOrNull()
            if (oldest != null) synthCache.remove(oldest)
        }
        synthCache[key] = generated
        generated
    }
}

/**
 * 纯数学合成一段带温暖泛音与磁带回声（Tape Delay）的电吉他清音 16-bit 小端单声道 PCM。
 * 零外部音频文件依赖，用于 Shine On 黑胶彩蛋的四音符交互。
 */
fun synthesizeShineOnTonePcm16(
    frequencyHz: Float,
    durationMs: Int = 2200,
    sampleRate: Int = 44100,
): ByteArray {
    val totalSamples = (sampleRate * durationMs.coerceIn(200, 4000) / 1000).coerceAtLeast(1)
    val dry = FloatArray(totalSamples)
    val twoPi = 2.0 * PI
    val freq = frequencyHz.toDouble()
    val detuneFreq = freq * 1.0032
    val attackSamples = (sampleRate * 0.014).toInt().coerceAtLeast(1)
    val releaseSamples = (sampleRate * 0.12).toInt().coerceAtLeast(1)

    for (i in 0 until totalSamples) {
        val t = i.toDouble() / sampleRate
        val attack = if (i < attackSamples) i.toDouble() / attackSamples else 1.0
        val release = if (i > totalSamples - releaseSamples) {
            ((totalSamples - i).toDouble() / releaseSamples).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        val env1 = exp(-t * 1.65)
        val env2 = exp(-t * 2.85)
        val env3 = exp(-t * 4.4)
        // 轻微颤音模拟清音延音呼吸感
        val vibrato = 1.0 + 0.0018 * sin(twoPi * 4.8 * t) * (1.0 - exp(-t * 2.5))
        val fundamental = sin(twoPi * freq * vibrato * t) * env1
        val chorus = sin(twoPi * detuneFreq * t + 0.7) * env1 * 0.32
        val harmonic2 = sin(twoPi * freq * 2.0 * t) * env2 * 0.26
        val harmonic3 = sin(twoPi * freq * 3.0 * t) * env3 * 0.11
        val sample = (fundamental + chorus + harmonic2 + harmonic3) * attack * release * 0.34
        dry[i] = sample.toFloat()
    }

    // 两拍磁带延迟回声（360ms 与 720ms），营造宽阔空间感
    val delay1 = (sampleRate * 0.36).toInt()
    val delay2 = (sampleRate * 0.72).toInt()
    val pcm = ByteArray(totalSamples * 2)
    for (i in 0 until totalSamples) {
        var mixed = dry[i].toDouble()
        if (i >= delay1) mixed += dry[i - delay1] * 0.34
        if (i >= delay2) mixed += dry[i - delay2] * 0.14
        val shaped = tanh(mixed * 1.15)
        val s = (shaped * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        pcm[i * 2] = (s and 0xFF).toByte()
        pcm[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
    }
    return pcm
}

/** 复音乐谱合成用的单音事件。 */
data class SynthScoreNote(
    val startMs: Long,
    val durationMs: Int,
    val frequencyHz: Float,
    val gain: Float = 1f,
    val isPad: Boolean = false,
)

/**
 * 将整段乐谱（主旋律 + 和声衬底）按采样精确混音为单份 16-bit 小端单声道 PCM，
 * 避免逐音开启音频设备带来的延迟抖动与并发信号量丢音。
 */
fun synthesizeShineOnScorePcm16(
    notes: List<SynthScoreNote>,
    totalDurationMs: Long,
    sampleRate: Int = 44100,
): ByteArray {
    val totalSamples = (sampleRate.toLong() * totalDurationMs.coerceIn(500L, 30_000L) / 1000L).toInt().coerceAtLeast(1)
    val dry = FloatArray(totalSamples)
    val twoPi = 2.0 * PI

    for (note in notes) {
        val startSample = (sampleRate.toLong() * note.startMs.coerceAtLeast(0L) / 1000L).toInt()
        if (startSample >= totalSamples) continue
        val durSamples = (sampleRate.toLong() * note.durationMs.coerceIn(80, 8000) / 1000L).toInt().coerceAtLeast(1)
        val endSample = (startSample + durSamples).coerceAtMost(totalSamples)
        val freq = note.frequencyHz.toDouble()
        val detuneFreq = freq * if (note.isPad) 1.0022 else 1.0028
        val attackSamples = (sampleRate * if (note.isPad) 0.14 else 0.016).toInt().coerceAtLeast(1)
        val releaseSamples = (sampleRate * if (note.isPad) 0.28 else 0.09).toInt().coerceAtLeast(1)
        val baseGain = note.gain.toDouble() * if (note.isPad) 0.14 else 0.30

        for (i in startSample until endSample) {
            val local = i - startSample
            val t = local.toDouble() / sampleRate
            val attack = if (local < attackSamples) local.toDouble() / attackSamples else 1.0
            val remaining = endSample - i
            val release = if (remaining < releaseSamples) {
                (remaining.toDouble() / releaseSamples).coerceIn(0.0, 1.0)
            } else {
                1.0
            }
            val sample = if (note.isPad) {
                // 温暖的风琴/合成器铺底（基频 + 轻柔泛音）
                val padEnv = 0.85 + 0.15 * exp(-t * 0.6)
                val f1 = sin(twoPi * freq * t)
                val f1b = sin(twoPi * detuneFreq * t + 0.5) * 0.45
                val f2 = sin(twoPi * freq * 2.0 * t) * 0.14
                (f1 + f1b + f2) * padEnv * attack * release * baseGain
            } else {
                // 主旋律：清澈电吉他/人声引导音色，延音自然不浑浊
                val env1 = exp(-t * 1.15)
                val env2 = exp(-t * 2.4)
                val env3 = exp(-t * 4.2)
                val vibrato = 1.0 + 0.0014 * sin(twoPi * 4.6 * t) * (1.0 - exp(-t * 3.0))
                val f1 = sin(twoPi * freq * vibrato * t) * env1
                val chorus = sin(twoPi * detuneFreq * t + 0.6) * env1 * 0.25
                val f2 = sin(twoPi * freq * 2.0 * t) * env2 * 0.22
                val f3 = sin(twoPi * freq * 3.0 * t) * env3 * 0.08
                (f1 + chorus + f2 + f3) * attack * release * baseGain
            }
            dry[i] += sample.toFloat()
        }
    }

    // 柔和的空间回声（320ms），保留清晰节奏不糊音
    val delay1 = (sampleRate * 0.32).toInt()
    val pcm = ByteArray(totalSamples * 2)
    for (i in 0 until totalSamples) {
        var mixed = dry[i].toDouble()
        if (i >= delay1) mixed += dry[i - delay1] * 0.22
        val shaped = tanh(mixed * 1.08)
        val s = (shaped * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        pcm[i * 2] = (s and 0xFF).toByte()
        pcm[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
    }
    return pcm
}

/**
 * 为 16-bit 小端单声道 PCM 拼装标准 44 字节 RIFF/WAVE 头，供 iOS `AVAudioPlayer` 等需要容器头的平台播放。
 */
fun wrapPcm16MonoAsWav(
    pcm: ByteArray,
    sampleRate: Int = 44100,
): ByteArray {
    val dataSize = pcm.size
    val byteRate = sampleRate * 2
    val out = ByteArray(44 + dataSize)
    fun putAscii(offset: Int, text: String) {
        for (i in text.indices) out[offset + i] = text[i].code.toByte()
    }
    fun putIntLE(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
    fun putShortLE(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
    putAscii(0, "RIFF")
    putIntLE(4, 36 + dataSize)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLE(16, 16) // PCM fmt chunk size
    putShortLE(20, 1) // AudioFormat = PCM
    putShortLE(22, 1) // NumChannels = 1 (mono)
    putIntLE(24, sampleRate)
    putIntLE(28, byteRate)
    putShortLE(32, 2) // BlockAlign = 2 bytes/sample
    putShortLE(34, 16) // BitsPerSample = 16
    putAscii(36, "data")
    putIntLE(40, dataSize)
    pcm.copyInto(out, destinationOffset = 44)
    return out
}
