package dev.piko.shared.media.subtitle

import kotlin.math.abs
import kotlin.math.roundToLong

data class SubtitleCueItem(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val plainText: String,
)

/**
 * 轻量对白索引抽取器：从 UTF-8 字幕文本提取只读的纯对白列表，过滤 ASS 定位特效（`\pos` / `\move`）、
 * 长于 15 秒的静态屏幕注记及空对白，共同服务于「按句对齐」、参考字幕 FFT 与单窗 VAD 栅格化。
 */
object SubtitleCueIndex {
    private val SRT_TIMING_REGEX = Regex(
        """^[ \t]*([0-9]{1,4}):([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3})[ \t]*-->[ \t]*([0-9]{1,4}):([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3}).*$""",
    )
    private val VTT_TIMING_REGEX = Regex(
        """^[ \t]*(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3})[ \t]*-->[ \t]*(?:([0-9]{1,4}):)?([0-9]{2}):([0-9]{2})[,.]([0-9]{1,3}).*$""",
    )
    private val ASS_OVERRIDE_BLOCK_REGEX = Regex("""\{[^}]*\}""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val STATIC_ASS_TAG_REGEX = Regex("""\\(?:pos|move|org|clip|iclip)[ \t]*\(""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]+""")

    private const val MAX_DIALOGUE_CUE_DURATION_MS = 15_000L

    fun parse(utf8Bytes: ByteArray, format: SubtitleFormat): List<SubtitleCueItem> {
        val text = SubtitleTimelineRewriter.stripUtf8Bom(utf8Bytes).decodeToString()
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        return when (format) {
            SubtitleFormat.SRT -> parseSrt(normalized)
            SubtitleFormat.VTT -> parseVtt(normalized)
            SubtitleFormat.ASS, SubtitleFormat.SSA -> parseAss(normalized)
        }
    }

    /**
     * 按当前校准参数 `(scaleA, offsetB)` 估算播放点附近的对白列表，按时间接近度排序以便「按句对齐」点选。
     */
    fun nearbyCues(
        cues: List<SubtitleCueItem>,
        videoPosMs: Long,
        scaleA: Double = 1.0,
        offsetB: Long = 0L,
        windowRadiusMs: Long = 90_000L,
        maxCount: Int = 40,
    ): List<SubtitleCueItem> {
        if (cues.isEmpty()) return emptyList()
        val around = cues.filter { cue ->
            val mappedStart = (scaleA * cue.startMs + offsetB).roundToLong()
            abs(mappedStart - videoPosMs) <= windowRadiusMs
        }
        val pool = if (around.isNotEmpty()) around else cues
        return pool.sortedBy { cue ->
            val mappedStart = (scaleA * cue.startMs + offsetB).roundToLong()
            abs(mappedStart - videoPosMs)
        }.take(maxCount).sortedBy { it.startMs }
    }

    fun searchCues(
        cues: List<SubtitleCueItem>,
        query: String,
        maxCount: Int = 60,
    ): List<SubtitleCueItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return cues.take(maxCount)
        return cues.asSequence()
            .filter { it.plainText.contains(trimmed, ignoreCase = true) }
            .take(maxCount)
            .toList()
    }

    private fun parseSrt(normalizedLf: String): List<SubtitleCueItem> {
        val blocks = SubtitleTimelineRewriter.splitBlocks(normalizedLf)
        val out = ArrayList<SubtitleCueItem>(blocks.size)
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
            val startMs = SubtitleTimelineRewriter.parseHmsMillis(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
            val endMs = SubtitleTimelineRewriter.parseHmsMillis(match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8])
            if (endMs <= startMs || endMs - startMs > MAX_DIALOGUE_CUE_DURATION_MS) continue
            val rawBody = block.drop(timingIdx + 1).joinToString(" ")
            if (STATIC_ASS_TAG_REGEX.containsMatchIn(rawBody)) continue
            val plain = cleanCueText(rawBody) ?: continue
            out += SubtitleCueItem(index = out.size, startMs = startMs, endMs = endMs, plainText = plain)
        }
        return out
    }

    private fun parseVtt(normalizedLf: String): List<SubtitleCueItem> {
        val blocks = SubtitleTimelineRewriter.splitBlocks(normalizedLf)
        val out = ArrayList<SubtitleCueItem>(blocks.size)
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
            if (endMs <= startMs || endMs - startMs > MAX_DIALOGUE_CUE_DURATION_MS) continue
            val rawBody = block.drop(timingIdx + 1).joinToString(" ")
            if (STATIC_ASS_TAG_REGEX.containsMatchIn(rawBody)) continue
            val plain = cleanCueText(rawBody) ?: continue
            out += SubtitleCueItem(index = out.size, startMs = startMs, endMs = endMs, plainText = plain)
        }
        return out
    }

    private fun parseAss(normalizedLf: String): List<SubtitleCueItem> {
        val out = ArrayList<SubtitleCueItem>()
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
            if (startCol < 0 || endCol < 0 || textCol < 0 || formatCount <= maxOf(startCol, endCol, textCol)) continue
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            val payload = trimmed.substringAfter(':').trimStart()
            val fields = payload.split(',', limit = formatCount)
            if (fields.size <= maxOf(startCol, endCol, textCol)) continue
            val startMs = SubtitleTimelineRewriter.parseAssCentisToMs(fields[startCol].trim()) ?: continue
            val endMs = SubtitleTimelineRewriter.parseAssCentisToMs(fields[endCol].trim()) ?: continue
            if (endMs <= startMs || endMs - startMs > MAX_DIALOGUE_CUE_DURATION_MS) continue
            val rawText = fields[textCol]
            if (STATIC_ASS_TAG_REGEX.containsMatchIn(rawText)) continue
            val plain = cleanCueText(rawText.replace("\\N", " ").replace("\\n", " ").replace("\\h", " ")) ?: continue
            out += SubtitleCueItem(index = out.size, startMs = startMs, endMs = endMs, plainText = plain)
        }
        return out
    }

    private fun cleanCueText(raw: String): String? {
        val stripped = raw
            .replace(ASS_OVERRIDE_BLOCK_REGEX, "")
            .replace(HTML_TAG_REGEX, "")
            .replace('\n', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        return stripped.takeIf { it.isNotBlank() }
    }
}
