package dev.piko.shared.media.subtitle

import kotlin.math.roundToLong

enum class SubtitleFormat(val extension: String) {
    SRT("srt"),
    VTT("vtt"),
    ASS("ass"),
    SSA("ssa"),
    ;

    companion object {
        fun fromFileName(name: String?): SubtitleFormat? {
            val ext = name?.substringAfterLast('.', "")?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.extension == ext }
        }
    }
}

data class SubtitleRewriteResult(
    val bytes: ByteArray,
    val rewrittenCueCount: Int,
    val droppedCueCount: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleRewriteResult) return false
        return rewrittenCueCount == other.rewrittenCueCount &&
            droppedCueCount == other.droppedCueCount &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + rewrittenCueCount
        result = 31 * result + droppedCueCount
        return result
    }
}

/**
 * 纯 Kotlin 非破坏性字幕时间轴重写引擎。
 *
 * 按格式（SRT / VTT / ASS / SSA）仅替换对白时间戳并保持样式、特效标签、注释块与行尾修饰完全原样保留；
 * 全文件严格仅使用 `[0-9]` 数字字符类，满足 `AndroidRegexGuardTest`。
 */
object SubtitleTimelineRewriter {
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val SRT_TIMING_REGEX = Regex(
        """^[ \t]*([0-9]{1,4}):([0-9]{2}):([0-9]{2})([,.])([0-9]{1,3})([ \t]*-->[ \t]*)([0-9]{1,4}):([0-9]{2}):([0-9]{2})([,.])([0-9]{1,3})(.*)$""",
    )
    private val VTT_TIMING_REGEX = Regex(
        """^[ \t]*(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})([,.])([0-9]{1,3})([ \t]*-->[ \t]*)(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})([,.])([0-9]{1,3})(.*)$""",
    )
    private val ASS_TIME_REGEX = Regex("""^([0-9]+):([0-9]{2}):([0-9]{2})\.([0-9]{1,3})$""")
    private val ASS_OVERRIDE_BLOCK_REGEX = Regex("""\{[^}]*\}""")
    private val ASS_T_TAG_REGEX = Regex("""(\\t\([ \t]*)(-?[0-9]+)([ \t]*,[ \t]*)(-?[0-9]+)([ \t]*,)""")
    private val ASS_MOVE_TIMED_REGEX = Regex(
        """(\\move\([ \t]*-?[0-9]+(?:\.[0-9]+)?[ \t]*,[ \t]*-?[0-9]+(?:\.[0-9]+)?[ \t]*,[ \t]*-?[0-9]+(?:\.[0-9]+)?[ \t]*,[ \t]*-?[0-9]+(?:\.[0-9]+)?[ \t]*,[ \t]*)(-?[0-9]+)([ \t]*,[ \t]*)(-?[0-9]+)([ \t]*\))""",
    )
    private val DIGITS_ONLY_REGEX = Regex("""^[0-9]+$""")

    fun hasUtf8Bom(bytes: ByteArray): Boolean =
        bytes.size >= 3 && bytes[0] == UTF8_BOM[0] && bytes[1] == UTF8_BOM[1] && bytes[2] == UTF8_BOM[2]

    fun stripUtf8Bom(bytes: ByteArray): ByteArray =
        if (hasUtf8Bom(bytes)) bytes.copyOfRange(3, bytes.size) else bytes

    fun rewrite(
        utf8Bytes: ByteArray,
        format: SubtitleFormat,
        scaleA: Double,
        offsetB: Long,
        preserveUtf8Bom: Boolean = false,
    ): SubtitleRewriteResult {
        val text = stripUtf8Bom(utf8Bytes).decodeToString()
        val lineBreak = detectLineBreak(text)
        val (rewrittenText, rewrittenCount, droppedCount) = when (format) {
            SubtitleFormat.SRT -> rewriteSrt(text, lineBreak, scaleA, offsetB)
            SubtitleFormat.VTT -> rewriteVtt(text, lineBreak, scaleA, offsetB)
            SubtitleFormat.ASS, SubtitleFormat.SSA -> rewriteAss(text, lineBreak, scaleA, offsetB)
        }
        val bodyBytes = rewrittenText.encodeToByteArray()
        val outBytes = if (preserveUtf8Bom && format != SubtitleFormat.VTT) {
            UTF8_BOM + bodyBytes
        } else {
            bodyBytes
        }
        return SubtitleRewriteResult(
            bytes = outBytes,
            rewrittenCueCount = rewrittenCount,
            droppedCueCount = droppedCount,
        )
    }

    internal fun transformRange(
        startMs: Long,
        endMs: Long,
        scaleA: Double,
        offsetB: Long,
        minStepFloorMs: Long = 1L,
    ): Pair<Long, Long>? {
        val originalDuration = (endMs - startMs).coerceAtLeast(0L)
        val rawStart = (scaleA * startMs.toDouble() + offsetB.toDouble()).roundToLong()
        val rawEnd = (scaleA * endMs.toDouble() + offsetB.toDouble()).roundToLong()
        if (rawEnd <= 0L) return null
        val clampedStart = rawStart.coerceAtLeast(0L)
        val minProtectedDuration = when {
            originalDuration <= 0L -> 0L
            rawStart < 0L -> maxOf(minStepFloorMs, minOf(originalDuration, MIN_CUE_DURATION_MS))
            else -> minStepFloorMs
        }
        val safeEnd = maxOf(rawEnd, clampedStart + minProtectedDuration)
        return clampedStart to safeEnd
    }

    private fun rewriteSrt(
        text: String,
        lineBreak: String,
        scaleA: Double,
        offsetB: Long,
    ): Triple<String, Int, Int> {
        val hasTrailingNewline = text.endsWith("\n") || text.endsWith("\r")
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = splitBlocks(normalized)
        val keptBlocks = ArrayList<Pair<List<String>, Boolean>>(blocks.size)
        var rewritten = 0
        var dropped = 0

        for (block in blocks) {
            if (block.isEmpty() || block.all { it.isBlank() }) continue
            var timingIdx = -1
            var match: MatchResult? = null
            for (i in 0 until minOf(2, block.size)) {
                val m = SRT_TIMING_REGEX.matchEntire(block[i].trimEnd())
                if (m != null) {
                    timingIdx = i
                    match = m
                    break
                }
            }
            if (timingIdx < 0 || match == null) {
                keptBlocks += block to false
                continue
            }
            val startMs = parseHmsMillis(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[5])
            val endMs = parseHmsMillis(match.groupValues[7], match.groupValues[8], match.groupValues[9], match.groupValues[11])
            val transformed = transformRange(startMs, endMs, scaleA, offsetB)
            if (transformed == null) {
                dropped++
                continue
            }
            val (newStart, newEnd) = transformed
            val sep1 = match.groupValues[4]
            val arrow = match.groupValues[6]
            val sep2 = match.groupValues[10]
            val tail = match.groupValues[12]
            val updatedTiming = "${formatSrtMillis(newStart, sep1)}$arrow${formatSrtMillis(newEnd, sep2)}$tail"
            val updatedLines = block.toMutableList()
            updatedLines[timingIdx] = updatedTiming
            val hasNumericIndex = timingIdx == 1 && DIGITS_ONLY_REGEX.matches(updatedLines[0].trim())
            keptBlocks += updatedLines to hasNumericIndex
            rewritten++
        }

        val outBlocks = ArrayList<String>(keptBlocks.size)
        var nextCueNum = 1
        for ((lines, hasIndex) in keptBlocks) {
            val finalLines = if (dropped > 0 && hasIndex) {
                lines.toMutableList().apply { this[0] = nextCueNum.toString() }
            } else {
                lines
            }
            if (hasIndex) nextCueNum++
            outBlocks += finalLines.joinToString(lineBreak)
        }
        val joined = outBlocks.joinToString(lineBreak + lineBreak)
        val finalText = if (hasTrailingNewline && joined.isNotEmpty()) "$joined$lineBreak" else joined
        return Triple(finalText, rewritten, dropped)
    }

    private fun rewriteVtt(
        text: String,
        lineBreak: String,
        scaleA: Double,
        offsetB: Long,
    ): Triple<String, Int, Int> {
        val hasTrailingNewline = text.endsWith("\n") || text.endsWith("\r")
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = splitBlocks(normalized)
        val outBlocks = ArrayList<String>(blocks.size)
        var rewritten = 0
        var dropped = 0

        for ((blockIndex, block) in blocks.withIndex()) {
            if (block.isEmpty() || block.all { it.isBlank() }) continue
            val firstTrimmed = block.first().trimStart()
            val isMetaBlock = (blockIndex == 0 && firstTrimmed.startsWith("WEBVTT")) ||
                firstTrimmed.startsWith("NOTE") ||
                firstTrimmed.startsWith("STYLE") ||
                firstTrimmed.startsWith("REGION")
            if (isMetaBlock) {
                outBlocks += block.joinToString(lineBreak)
                continue
            }
            var timingIdx = -1
            var match: MatchResult? = null
            for (i in 0 until minOf(2, block.size)) {
                val m = VTT_TIMING_REGEX.matchEntire(block[i].trimEnd())
                if (m != null) {
                    timingIdx = i
                    match = m
                    break
                }
            }
            if (timingIdx < 0 || match == null) {
                outBlocks += block.joinToString(lineBreak)
                continue
            }
            val startHours = match.groupValues[1]
            val endHours = match.groupValues[7]
            val startMs = parseHmsMillis(startHours.ifEmpty { "0" }, match.groupValues[2], match.groupValues[3], match.groupValues[5])
            val endMs = parseHmsMillis(endHours.ifEmpty { "0" }, match.groupValues[8], match.groupValues[9], match.groupValues[11])
            val transformed = transformRange(startMs, endMs, scaleA, offsetB)
            if (transformed == null) {
                dropped++
                continue
            }
            val (newStart, newEnd) = transformed
            val sep1 = match.groupValues[4]
            val arrow = match.groupValues[6]
            val sep2 = match.groupValues[10]
            val tail = match.groupValues[12]
            val forceHours1 = startHours.isNotEmpty() || newStart >= 3_600_000L
            val forceHours2 = endHours.isNotEmpty() || newEnd >= 3_600_000L
            val updatedTiming = "${formatVttMillis(newStart, sep1, forceHours1)}$arrow${formatVttMillis(newEnd, sep2, forceHours2)}$tail"
            val updatedLines = block.toMutableList()
            updatedLines[timingIdx] = updatedTiming
            outBlocks += updatedLines.joinToString(lineBreak)
            rewritten++
        }

        val joined = outBlocks.joinToString(lineBreak + lineBreak)
        val finalText = if (hasTrailingNewline && joined.isNotEmpty()) "$joined$lineBreak" else joined
        return Triple(finalText, rewritten, dropped)
    }

    private fun rewriteAss(
        text: String,
        lineBreak: String,
        scaleA: Double,
        offsetB: Long,
    ): Triple<String, Int, Int> {
        val hasTrailingNewline = text.endsWith("\n") || text.endsWith("\r")
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n').let { if (hasTrailingNewline && it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it }
        val outLines = ArrayList<String>(lines.size)

        var inEvents = false
        var startCol = -1
        var endCol = -1
        var formatCount = 0
        var rewritten = 0
        var dropped = 0

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                if (!inEvents) {
                    startCol = -1
                    endCol = -1
                    formatCount = 0
                }
                outLines += line
                continue
            }
            if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
                val spec = trimmed.substringAfter(':')
                val columns = spec.split(',').map { it.trim().lowercase() }
                startCol = columns.indexOf("start")
                endCol = columns.indexOf("end")
                formatCount = columns.size
                outLines += line
                continue
            }
            if (inEvents && startCol >= 0 && endCol >= 0 && formatCount > maxOf(startCol, endCol)) {
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim()
                    val isDialogue = key.equals("Dialogue", ignoreCase = true)
                    val isComment = key.equals("Comment", ignoreCase = true)
                    if (isDialogue || isComment) {
                        val afterColon = line.substring(colonIdx + 1)
                        val leadingSpaces = afterColon.takeWhile { it == ' ' || it == '\t' }
                        val payload = afterColon.substring(leadingSpaces.length)
                        val fields = payload.split(',', limit = formatCount).toMutableList()
                        if (fields.size > maxOf(startCol, endCol)) {
                            val startMs = parseAssCentisToMs(fields[startCol].trim())
                            val endMs = parseAssCentisToMs(fields[endCol].trim())
                            if (startMs != null && endMs != null && !(isComment && startMs == 0L && endMs == 0L)) {
                                val rawStart = (scaleA * startMs.toDouble() + offsetB.toDouble()).roundToLong()
                                val transformed = transformRange(startMs, endMs, scaleA, offsetB, minStepFloorMs = 10L)
                                if (transformed == null) {
                                    dropped++
                                    continue
                                }
                                val (newStart, newEnd) = transformed
                                val clampShiftMs = (newStart - rawStart).coerceAtLeast(0L)
                                fields[startCol] = formatAssMillis(newStart)
                                fields[endCol] = formatAssMillis(newEnd)
                                val textCol = formatCount - 1
                                if ((kotlin.math.abs(scaleA - 1.0) >= 1e-7 || clampShiftMs > 0L) && textCol > maxOf(startCol, endCol) && textCol < fields.size) {
                                    fields[textCol] = transformAssInlineRelativeTimings(fields[textCol], scaleA, clampShiftMs)
                                }
                                outLines += "${line.substring(0, colonIdx + 1)}$leadingSpaces${fields.joinToString(",")}"
                                rewritten++
                                continue
                            }
                        }
                    }
                }
            }
            outLines += line
        }

        val joined = outLines.joinToString(lineBreak)
        val finalText = if (hasTrailingNewline && lines.isNotEmpty()) "$joined$lineBreak" else joined
        return Triple(finalText, rewritten, dropped)
    }

    internal fun splitBlocks(normalizedLf: String): List<List<String>> {
        val result = ArrayList<List<String>>()
        val current = ArrayList<String>()
        for (line in normalizedLf.split('\n')) {
            if (line.isBlank()) {
                if (current.isNotEmpty()) {
                    result += current.toList()
                    current.clear()
                }
            } else {
                current += line
            }
        }
        if (current.isNotEmpty()) {
            result += current.toList()
        }
        return result
    }

    private fun detectLineBreak(text: String): String =
        if (text.contains("\r\n")) "\r\n" else "\n"

    private fun transformAssInlineRelativeTimings(
        rawText: String,
        scaleA: Double,
        clampShiftMs: Long,
    ): String {
        if ('{' !in rawText || '\\' !in rawText) return rawText
        fun mapRelMs(rawVal: String): Long? {
            val ms = rawVal.toLongOrNull() ?: return null
            return ((scaleA * ms.toDouble()).roundToLong() - clampShiftMs).coerceAtLeast(0L)
        }
        return ASS_OVERRIDE_BLOCK_REGEX.replace(rawText) { blockMatch ->
            var block = blockMatch.value
            block = ASS_T_TAG_REGEX.replace(block) { m ->
                val orig1 = m.groupValues[2].toLongOrNull()
                val orig2 = m.groupValues[4].toLongOrNull()
                val mapped1 = mapRelMs(m.groupValues[2])
                var mapped2 = mapRelMs(m.groupValues[4])
                // ASS 规范中 \t(0, 0) 表示整句持续渐变；原本非 (0, 0) 经跨零截断归零后改写为 (0, 1) 保持即时完成
                if (orig1 != null && orig2 != null && (orig1 != 0L || orig2 != 0L) && mapped1 == 0L && mapped2 == 0L) {
                    mapped2 = 1L
                }
                "${m.groupValues[1]}${mapped1?.toString() ?: m.groupValues[2]}${m.groupValues[3]}${mapped2?.toString() ?: m.groupValues[4]}${m.groupValues[5]}"
            }
            block = ASS_MOVE_TIMED_REGEX.replace(block) { m ->
                val orig1 = m.groupValues[2].toLongOrNull()
                val orig2 = m.groupValues[4].toLongOrNull()
                val mapped1 = mapRelMs(m.groupValues[2])
                var mapped2 = mapRelMs(m.groupValues[4])
                if (orig1 != null && orig2 != null && (orig1 != 0L || orig2 != 0L) && mapped1 == 0L && mapped2 == 0L) {
                    mapped2 = 1L
                }
                "${m.groupValues[1]}${mapped1?.toString() ?: m.groupValues[2]}${m.groupValues[3]}${mapped2?.toString() ?: m.groupValues[4]}${m.groupValues[5]}"
            }
            block
        }
    }

    internal fun parseFractionMillis(frac: String): Long = when (frac.length) {
        1 -> frac.toLong() * 100L
        2 -> frac.toLong() * 10L
        3 -> frac.toLong()
        else -> frac.take(3).padEnd(3, '0').toLong()
    }

    internal fun parseHmsMillis(h: String, m: String, s: String, ms: String): Long =
        (h.toLong() * 3600L + m.toLong() * 60L + s.toLong()) * 1000L + parseFractionMillis(ms)

    internal fun parseAssCentisToMs(raw: String): Long? {
        val m = ASS_TIME_REGEX.matchEntire(raw) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val sec = m.groupValues[3].toLongOrNull() ?: return null
        val frac = m.groupValues[4]
        if (frac.any { !it.isDigit() }) return null
        return ((h * 3600L + min * 60L + sec) * 1000L) + parseFractionMillis(frac)
    }

    private fun formatSrtMillis(millis: Long, sep: String): String {
        val safe = millis.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val ms = safe % 1000L
        val h = totalSec / 3600L
        val m = (totalSec / 60L) % 60L
        val s = totalSec % 60L
        return "${h.pad2()}:${m.pad2()}:${s.pad2()}$sep${ms.pad3()}"
    }

    private fun formatVttMillis(millis: Long, sep: String, includeHours: Boolean): String {
        val safe = millis.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val ms = safe % 1000L
        val h = totalSec / 3600L
        val m = (totalSec / 60L) % 60L
        val s = totalSec % 60L
        return if (includeHours || h > 0L) {
            "${h.pad2()}:${m.pad2()}:${s.pad2()}$sep${ms.pad3()}"
        } else {
            "${m.pad2()}:${s.pad2()}$sep${ms.pad3()}"
        }
    }

    private fun formatAssMillis(millis: Long): String {
        val totalCs = ((millis.coerceAtLeast(0L)) + 5L) / 10L
        val h = totalCs / 360_000L
        val m = (totalCs / 6_000L) % 60L
        val s = (totalCs / 100L) % 60L
        val cs = totalCs % 100L
        return "$h:${m.pad2()}:${s.pad2()}.${cs.pad2()}"
    }

    private fun Long.pad2(): String = toString().padStart(2, '0')
    private fun Long.pad3(): String = toString().padStart(3, '0')

    private const val MIN_CUE_DURATION_MS = 200L
}
