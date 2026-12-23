package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.SubtitleEncoding
import dev.piko.shared.media.player.detectSubtitleLanguageFromUtf8Bytes

object OnlineSubtitleValidator {
    private const val MAX_REPLACEMENT_CHAR_RATIO = 0.05
    private const val MIN_VALID_LETTER_RATIO = 0.25
    private const val MIN_MEANINGFUL_LETTERS = 6

    private val SRT_OR_VTT_TIME_ARROW = Regex("""[0-9]{1,2}:[0-9]{2}:[0-9]{2}[,.][0-9]{2,3}\s*-->\s*[0-9]{1,2}:[0-9]{2}:[0-9]{2}[,.][0-9]{2,3}|[0-9]{2}:[0-9]{2}\.[0-9]{3}\s*-->\s*[0-9]{2}:[0-9]{2}\.[0-9]{3}""")
    private val SRT_INDEX_LINE = Regex("""^[0-9]+$""")
    private val ASS_TAG_REGEX = Regex("""\{[^}]*\}""")
    private val ASS_DRAWING_MODE_REGEX = Regex("""\\p[1-9]""")
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")

    fun validateAndNormalize(
        rawBytes: ByteArray,
        fileName: String,
    ): OnlineSubtitleDownloadResult {
        if (rawBytes.isEmpty()) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕文件为空，请尝试下一条", "Subtitle file is empty; please try another one", "字幕ファイルが空です。別の候補をお試しください", "자막 파일이 비어 있습니다. 다른 항목을 선택해 주세요", "字幕檔案為空，請嘗試下一條"),
            )
        }
        if (rawBytes.size > MAX_ONLINE_SUBTITLE_BYTES) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕文件过大，已拦截", "Subtitle file is too large and was rejected", "字幕ファイルが大きすぎるため拒否されました", "자막 파일이 너무 커서 차단되었습니다", "字幕檔案過大，已攔截"),
            )
        }

        // 先规范化为 UTF-8（GB18030 / GBK / Big5 / Shift_JIS / UTF-16），再执行内容校验，避免误杀正常 GBK 字幕
        val utf8Bytes = SubtitleEncoding.current.normalizeToUtf8(rawBytes)
        val text = utf8Bytes.decodeToString()
        if (text.isBlank()) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕内容为空，请尝试下一条", "Subtitle content is blank; please try another one", "字幕の内容が空です。別の候補をお試しください", "자막 내용이 비어 있습니다. 다른 항목을 선택해 주세요", "字幕內容為空，請嘗試下一條"),
            )
        }

        val sampleLower = text.take(2048).lowercase()
        val hasSubtitleStructure = hasSubtitleMarkers(text)
        if (!hasSubtitleStructure && ("<!doctype html" in sampleLower || "<html" in sampleLower || "<head" in sampleLower || "<body" in sampleLower)) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("返回内容为网页而非字幕，请尝试下一条", "Response is an HTML page instead of subtitles", "字幕ではなくHTMLページが返されました", "자막이 아닌 웹 페이지가 반환되었습니다", "傳回內容為網頁而非字幕，請嘗試下一條"),
            )
        }
        if (!hasSubtitleStructure) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕格式无效或已损坏，请尝试下一条", "Invalid or corrupted subtitle format; try another one", "字幕形式が無効または破損しています", "자막 형식이 잘못되었거나 손상되었습니다", "字幕格式無效或已損壞，請嘗試下一條"),
            )
        }

        var nonWhitespaceCount = 0
        var replacementCount = 0
        var controlCount = 0
        for (ch in text) {
            if (ch.isWhitespace()) continue
            nonWhitespaceCount++
            if (ch == '\uFFFD') replacementCount++
            else if (ch.code < 0x20 || ch.code == 0x7F) controlCount++
        }
        if (nonWhitespaceCount == 0) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕内容为空，请尝试下一条", "Subtitle content is blank; please try another one", "字幕の内容が空です", "자막 내용이 비어 있습니다", "字幕內容為空，請嘗試下一條"),
            )
        }
        if (replacementCount.toDouble() / nonWhitespaceCount > MAX_REPLACEMENT_CHAR_RATIO ||
            controlCount.toDouble() / nonWhitespaceCount > 0.03
        ) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("检测到字幕正文乱码，请尝试下一条", "Garbled subtitle text detected; please try another one", "文字化けした字幕が検出されました。別の候補をお試しください", "깨진 자막이 감지되었습니다. 다른 항목을 선택해 주세요", "偵測到字幕正文亂碼，請換下一條"),
            )
        }

        val dialogue = extractDialogueText(text)
        var meaningfulLetters = 0
        var dialogueNonWhitespace = 0
        for (ch in dialogue) {
            if (ch.isWhitespace()) continue
            dialogueNonWhitespace++
            val code = ch.code
            val isMeaningful = code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF ||
                code in 0x3040..0x30FF ||
                code in 0xAC00..0xD7A3 ||
                code in 'A'.code..'Z'.code ||
                code in 'a'.code..'z'.code ||
                code in 0x00C0..0x024F
            if (isMeaningful) meaningfulLetters++
        }
        if (meaningfulLetters < MIN_MEANINGFUL_LETTERS ||
            (dialogueNonWhitespace > 0 && meaningfulLetters.toDouble() / dialogueNonWhitespace < MIN_VALID_LETTER_RATIO)
        ) {
            return OnlineSubtitleDownloadResult.RejectedBadSubtitle(
                tr("字幕正文有效字符过少或存在乱码，请尝试下一条", "Subtitle contains too few valid characters; please try another one", "有効な文字が少なすぎるか文字化けしています", "유효한 문자가 너무 적거나 깨져 있습니다", "字幕正文有效字元過少或亂碼，請換下一條"),
            )
        }

        val detectedLanguage = detectSubtitleLanguageFromUtf8Bytes(utf8Bytes, fileName)
        return OnlineSubtitleDownloadResult.Success(
            DownloadedSubtitle(
                fileName = fileName,
                utf8Bytes = utf8Bytes,
                detectedLanguage = detectedLanguage,
            ),
        )
    }

    private fun hasSubtitleMarkers(text: String): Boolean {
        if (SRT_OR_VTT_TIME_ARROW.containsMatchIn(text)) return true
        val hasAssSection = text.contains("[Script Info]", ignoreCase = true) ||
            text.contains("[Events]", ignoreCase = true)
        val hasDialogue = text.contains("Dialogue:", ignoreCase = true)
        return hasAssSection && hasDialogue
    }

    private fun extractDialogueText(text: String): String {
        val isAss = (text.contains("[Script Info]", ignoreCase = true) || text.contains("[Events]", ignoreCase = true)) &&
            text.contains("Dialogue:", ignoreCase = true)
        val sb = StringBuilder(minOf(text.length, 32 * 1024))
        var count = 0
        var inAssEvents = false
        for (rawLine in text.lineSequence()) {
            if (count >= 400 || sb.length >= 16 * 1024) break
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (isAss) {
                if (line.startsWith("[") && line.endsWith("]")) {
                    inAssEvents = line.equals("[Events]", ignoreCase = true)
                    continue
                }
                if (!inAssEvents) continue
                if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
                val parts = line.split(',', limit = 10)
                if (parts.size < 10) continue
                val rawBody = parts[9]
                if (ASS_DRAWING_MODE_REGEX.containsMatchIn(rawBody)) continue
                val cleaned = rawBody
                    .replace(ASS_TAG_REGEX, "")
                    .replace("\\N", " ")
                    .replace("\\n", " ")
                    .trim()
                if (cleaned.isNotEmpty()) {
                    sb.append(cleaned).append('\n')
                    count++
                }
                continue
            }
            if (SRT_INDEX_LINE.matches(line)) continue
            if (SRT_OR_VTT_TIME_ARROW.containsMatchIn(line)) continue
            if (line.equals("WEBVTT", ignoreCase = true)) continue
            if (line.startsWith("[") && line.endsWith("]")) continue
            if (line.startsWith("Style:", ignoreCase = true) ||
                line.startsWith("Format:", ignoreCase = true) ||
                line.startsWith("Comment:", ignoreCase = true)
            ) {
                continue
            }
            val cleaned = line
                .replace(ASS_TAG_REGEX, "")
                .replace(HTML_TAG_REGEX, "")
                .replace("\\N", " ")
                .replace("\\n", " ")
                .trim()
            if (cleaned.isNotEmpty()) {
                sb.append(cleaned).append('\n')
                count++
            }
        }
        return sb.toString()
    }
}
