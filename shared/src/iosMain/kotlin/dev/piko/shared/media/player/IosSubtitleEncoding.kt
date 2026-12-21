@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.shared.media.player

import dev.piko.data.auth.AppLanguage
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFRangeMake
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithBytes
import platform.CoreFoundation.CFStringEncoding
import platform.CoreFoundation.CFStringGetCharacters
import platform.CoreFoundation.CFStringGetLength
import platform.CoreFoundation.UniCharVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFStringEncodingBig5
import platform.CoreFoundation.kCFStringEncodingDOSJapanese
import platform.CoreFoundation.kCFStringEncodingDOSKorean
import platform.CoreFoundation.kCFStringEncodingGB_18030_2000
import platform.CoreFoundation.kCFStringEncodingWindowsLatin1
import platform.darwin.UInt8Var

/**
 * iOS 多字节字幕转码器：基于 CoreFoundation 将 GB18030 / Big5 / Shift_JIS / EUC-KR / Windows-1252
 * 字幕字节按界面语言优先级与字形合理度打分无损规范化为 UTF-8，避免非 UTF-8 在线或本地字幕在 iOS 被误判乱码。
 */
object IosSubtitleTextTranscoder : SubtitleTextTranscoder {
    override fun decodeToString(
        bytes: ByteArray,
        effectiveLanguage: AppLanguage,
        systemLanguage: AppLanguage,
    ): String {
        if (bytes.isEmpty()) return ""
        BasicSubtitleTextTranscoder.decodeUnicodeIfRecognized(bytes)?.let { return it }
        if (BasicSubtitleTextTranscoder.isValidUtf8(bytes)) return bytes.decodeToString()
        val candidates = candidateEncodingsFor(effectiveLanguage, systemLanguage)
        var bestText: String? = null
        var bestScore = Int.MIN_VALUE
        for ((index, encoding) in candidates.withIndex()) {
            val decoded = decodeWithCoreFoundation(bytes, encoding) ?: continue
            // 结合解码文本中的合理文字比例与语言偏好优先级打分，防止 GB18030 贪婪吞掉 Big5/Shift_JIS/EUC-KR
            val score = scoreDecodedText(decoded) - index * 2
            if (score > bestScore) {
                bestScore = score
                bestText = decoded
            }
        }
        return bestText ?: bytes.decodeToString()
    }

    override fun normalizeToUtf8(
        bytes: ByteArray,
        effectiveLanguage: AppLanguage,
        systemLanguage: AppLanguage,
    ): ByteArray {
        if (bytes.isEmpty()) return bytes
        if (BasicSubtitleTextTranscoder.hasUtf8Bom(bytes)) {
            val stripped = bytes.copyOfRange(3, bytes.size)
            if (BasicSubtitleTextTranscoder.isValidUtf8(stripped)) return stripped
        }
        BasicSubtitleTextTranscoder.decodeUnicodeIfRecognized(bytes)?.let { return it.encodeToByteArray() }
        if (BasicSubtitleTextTranscoder.isValidUtf8(bytes)) return bytes
        return decodeToString(bytes, effectiveLanguage, systemLanguage).encodeToByteArray()
    }

    private fun candidateEncodingsFor(
        effectiveLanguage: AppLanguage,
        systemLanguage: AppLanguage,
    ): List<CFStringEncoding> {
        val primary = if (effectiveLanguage == AppLanguage.EN && systemLanguage != AppLanguage.EN) {
            systemLanguage
        } else {
            effectiveLanguage
        }
        val gb18030 = kCFStringEncodingGB_18030_2000.toUInt()
        val big5 = kCFStringEncodingBig5.toUInt()
        val shiftJis = kCFStringEncodingDOSJapanese.toUInt()
        val eucKr = kCFStringEncodingDOSKorean.toUInt()
        val win1252 = kCFStringEncodingWindowsLatin1.toUInt()
        return when (primary) {
            AppLanguage.ZH_HANT -> listOf(big5, gb18030, shiftJis, eucKr, win1252)
            AppLanguage.JA -> listOf(shiftJis, gb18030, big5, eucKr, win1252)
            AppLanguage.KO -> listOf(eucKr, gb18030, big5, shiftJis, win1252)
            else -> listOf(gb18030, big5, shiftJis, eucKr, win1252)
        }
    }

    private fun decodeWithCoreFoundation(bytes: ByteArray, encoding: CFStringEncoding): String? {
        val cfStr = bytes.usePinned { pinned ->
            CFStringCreateWithBytes(
                alloc = kCFAllocatorDefault,
                bytes = pinned.addressOf(0).reinterpret<UInt8Var>(),
                numBytes = bytes.size.toLong(),
                encoding = encoding,
                isExternalRepresentation = false,
            )
        } ?: return null
        return try {
            val length = CFStringGetLength(cfStr).toInt()
            if (length <= 0) return ""
            memScoped {
                val buffer = allocArray<UniCharVar>(length)
                CFStringGetCharacters(cfStr, CFRangeMake(0, length.toLong()), buffer)
                val chars = CharArray(length) { idx -> buffer[idx].toInt().toChar() }
                chars.concatToString()
            }
        } finally {
            CFRelease(cfStr)
        }
    }

    private fun scoreDecodedText(text: String): Int {
        val sampleLen = minOf(text.length, 4096)
        var score = 0
        for (i in 0 until sampleLen) {
            val code = text[i].code
            when {
                code == 0xFFFD -> score -= 40
                code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0D -> score -= 20
                code in 0x4E00..0x9FFF -> score += 3 // CJK 常用汉字
                code in 0x3040..0x30FF || code in 0xAC00..0xD7A3 -> score += 3 // 日文假名 / 韩文音节
                code in 0x3000..0x303F || code in 0xFF00..0xFFEF -> score += 2 // CJK 标点与全角
                code in 0x20..0x7E -> score += 1
                code in 0xE000..0xF8FF -> score -= 10 // 私用区乱码特征
            }
        }
        return score
    }
}
