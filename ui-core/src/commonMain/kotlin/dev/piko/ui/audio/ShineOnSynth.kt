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
