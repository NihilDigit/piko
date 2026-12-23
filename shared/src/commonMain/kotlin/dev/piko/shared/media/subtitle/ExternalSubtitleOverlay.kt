package dev.piko.shared.media.subtitle

import dev.piko.shared.media.player.SubtitleEncoding

/**
 * 供 Compose 字幕叠层实时渲染的单条外挂字幕对白（保留多行换行，已剥离 ASS/HTML 样式标签）。
 */
data class OverlaySubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * 已按起始时间排序的外挂文本字幕时间轴，支持带时间偏移（`delayMillis`）的高效查询。
 */
class ExternalSubtitleTimeline(
    val cues: List<OverlaySubtitleCue>,
) {
    /**
     * 查询播放时刻 [positionMillis] 应当展示的字幕文本；多条同时生效的对白按顺序换行合并。
     *
     * [delayMillis] 与 [dev.piko.shared.media.player.PlaybackBackend.setSubtitleDelay] 语义一致：
     * 正值表示字幕延后出现，故反查原始时间轴上的 `positionMillis - delayMillis`。
     */
    fun activeTextAt(positionMillis: Long, delayMillis: Long = 0L): String? {
        if (cues.isEmpty()) return null
        val targetMs = positionMillis - delayMillis
        if (targetMs < 0L) return null

        // 二分找到第一条 startMs > targetMs 的上界，再向前扫回活跃窗口
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= targetMs) lo = mid + 1 else hi = mid
        }
        val upperExclusive = lo
        if (upperExclusive == 0) return null

        // 最长单条对白不超过 MAX_CUE_DURATION_MS，向前扫描到 startMs < targetMs - MAX_CUE_DURATION_MS 即可提前终止
        val floorStartMs = targetMs - ExternalSubtitleOverlayParser.MAX_CUE_DURATION_MS
        val active = ArrayList<String>(2)
        var i = upperExclusive - 1
        while (i >= 0) {
            val cue = cues[i]
            if (cue.startMs < floorStartMs) break
            if (cue.endMs > targetMs && cue.startMs <= targetMs) {
                active.add(cue.text)
            }
            i--
        }
        if (active.isEmpty()) return null
        if (active.size == 1) return active[0]
        active.reverse()
        val deduped = LinkedHashSet<String>(active.size)
        for (line in active) deduped.add(line)
        return deduped.joinToString("\n")
    }

    companion object {
        val EMPTY = ExternalSubtitleTimeline(emptyList())
    }
}

/**
 * 面向 Compose 叠层渲染的外挂文本字幕解析器（SRT / VTT / ASS / SSA）。
 *
 * 与 [SubtitleCueIndex]（用于校准与对齐，会拍平换行并过滤长于 15s 的条目）不同，
 * 本解析器保留多行换行（含 ASS `\N` / `\n`），仅剔除样式标签与矢量绘图指令，使外挂字幕在
 * iOS（AVPlayer / VLC）下能以用户自定义字体与样式统一渲染。
 */
object ExternalSubtitleOverlayParser {
    internal const val MAX_CUE_DURATION_MS = 60_000L

    private val SRT_TIMING_REGEX = Regex(
        """^[ \t]*([0-9]{1,4}):([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3})[ \t]*-->[ \t]*([0-9]{1,4}):([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3}).*$""",
    )
    private val VTT_TIMING_REGEX = Regex(
        """^[ \t]*(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3})[ \t]*-->[ \t]*(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3}).*$""",
    )
    private val ASS_DRAWING_TAG_REGEX = Regex("""\\p[1-9]""")
    private val ASS_OVERRIDE_BLOCK_REGEX = Regex("""\{[^}]*\}""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]+""")

    fun parse(rawBytes: ByteArray, fileNameHint: String? = null): ExternalSubtitleTimeline {
        if (rawBytes.isEmpty()) return ExternalSubtitleTimeline.EMPTY
        val utf8Bytes = SubtitleEncoding.current.normalizeToUtf8(rawBytes)
        val text = SubtitleTimelineRewriter.stripUtf8Bom(utf8Bytes).decodeToString()
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val format = detectFormat(normalized, fileNameHint)
        val cues = when (format) {
            SubtitleFormat.SRT -> parseSrt(normalized)
            SubtitleFormat.VTT -> parseVtt(normalized)
            SubtitleFormat.ASS, SubtitleFormat.SSA -> parseAss(normalized)
        }
        if (cues.isEmpty()) return ExternalSubtitleTimeline.EMPTY
        cues.sortWith(compareBy<OverlaySubtitleCue> { it.startMs }.thenBy { it.endMs })
        return ExternalSubtitleTimeline(cues)
    }

    private fun detectFormat(normalizedLf: String, fileNameHint: String?): SubtitleFormat {
        val fromName = SubtitleFormat.fromFileName(fileNameHint)
        if (fromName != null) return fromName
        val head = normalizedLf.take(1024)
        return when {
            head.trimStart().startsWith("WEBVTT", ignoreCase = true) -> SubtitleFormat.VTT
            head.contains("[Script Info]", ignoreCase = true) || head.contains("[Events]", ignoreCase = true) -> SubtitleFormat.ASS
            else -> SubtitleFormat.SRT
        }
    }

    private fun parseSrt(normalizedLf: String): ArrayList<OverlaySubtitleCue> {
        val blocks = SubtitleTimelineRewriter.splitBlocks(normalizedLf)
        val out = ArrayList<OverlaySubtitleCue>(blocks.size)
        for (block in blocks) {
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
            if (timingIdx < 0 || match == null) continue
            val startMs = SubtitleTimelineRewriter.parseHmsMillis(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            val endMs = SubtitleTimelineRewriter.parseHmsMillis(
                match.groupValues[5],
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8],
            )
            if (endMs <= startMs || endMs - startMs > MAX_CUE_DURATION_MS) continue
            val body = block.drop(timingIdx + 1).joinToString("\n")
            val cleaned = cleanMultilineText(body) ?: continue
            out += OverlaySubtitleCue(startMs = startMs, endMs = endMs, text = cleaned)
        }
        return out
    }

    private fun parseVtt(normalizedLf: String): ArrayList<OverlaySubtitleCue> {
        val blocks = SubtitleTimelineRewriter.splitBlocks(normalizedLf)
        val out = ArrayList<OverlaySubtitleCue>(blocks.size)
        for ((idx, block) in blocks.withIndex()) {
            val firstTrimmed = block.firstOrNull()?.trimStart() ?: continue
            if ((idx == 0 && firstTrimmed.startsWith("WEBVTT")) ||
                firstTrimmed.startsWith("NOTE") ||
                firstTrimmed.startsWith("STYLE") ||
                firstTrimmed.startsWith("REGION")
            ) {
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
            if (timingIdx < 0 || match == null) continue
            val startMs = SubtitleTimelineRewriter.parseHmsMillis(
                match.groupValues[1].ifEmpty { "0" },
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            val endMs = SubtitleTimelineRewriter.parseHmsMillis(
                match.groupValues[5].ifEmpty { "0" },
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8],
            )
            if (endMs <= startMs || endMs - startMs > MAX_CUE_DURATION_MS) continue
            val body = block.drop(timingIdx + 1).joinToString("\n")
            val cleaned = cleanMultilineText(body) ?: continue
            out += OverlaySubtitleCue(startMs = startMs, endMs = endMs, text = cleaned)
        }
        return out
    }

    private fun parseAss(normalizedLf: String): ArrayList<OverlaySubtitleCue> {
        val out = ArrayList<OverlaySubtitleCue>()
        var inEvents = false
        var startCol = -1
        var endCol = -1
        var textCol = -1
        var formatCount = 0

        for (line in normalizedLf.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                if (!inEvents) {
                    startCol = -1
                    endCol = -1
                    textCol = -1
                    formatCount = 0
                }
                continue
            }
            if (!inEvents) continue
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
                startCol = cols.indexOf("start")
                endCol = cols.indexOf("end")
                textCol = cols.indexOf("text")
                formatCount = cols.size
                continue
            }
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            if (startCol < 0 || endCol < 0 || textCol < 0 || formatCount <= 0) continue

            val payload = trimmed.substringAfter(':').trimStart()
            val fields = payload.split(',', limit = formatCount)
            if (fields.size < formatCount) continue
            val startMs = SubtitleTimelineRewriter.parseAssCentisToMs(fields[startCol].trim()) ?: continue
            val endMs = SubtitleTimelineRewriter.parseAssCentisToMs(fields[endCol].trim()) ?: continue
            if (endMs <= startMs || endMs - startMs > MAX_CUE_DURATION_MS) continue

            val rawText = fields[textCol]
            if (ASS_DRAWING_TAG_REGEX.containsMatchIn(rawText)) continue
            val cleaned = cleanMultilineText(rawText) ?: continue
            out += OverlaySubtitleCue(startMs = startMs, endMs = endMs, text = cleaned)
        }
        return out
    }

    private fun cleanMultilineText(raw: String): String? {
        val withBreaks = raw
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
        val stripped = ASS_OVERRIDE_BLOCK_REGEX.replace(withBreaks, "")
            .let { HTML_TAG_REGEX.replace(it, "") }
        val lines = stripped.split('\n')
            .map { MULTI_SPACE_REGEX.replace(it, " ").trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        return lines.joinToString("\n")
    }
}
