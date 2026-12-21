package dev.piko.shared.media.subtitle

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

class SubtitleCatProvider(
    private val http: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
) : OnlineSubtitleProvider {
    override val source: OnlineSubtitleSource = OnlineSubtitleSource.SUBTITLECAT
    private val allowedDomain: String? = runCatching {
        Url(baseUrl.trim()).host.lowercase().removePrefix("www.").trimEnd('.').ifBlank { null }
    }.getOrNull()

    override suspend fun search(
        query: OnlineSubtitleQuery,
        config: OnlineSubtitlePrefs,
    ): Result<List<OnlineSubtitleCandidate>> = runSuspendCatching {
        val keyword = query.keyword.trim()
        if (keyword.isEmpty()) return@runSuspendCatching emptyList()

        val searchUrl = "${baseUrl.trimEnd('/')}/index.php"
        val html = fetchTextWithFallback(
            url = searchUrl,
            timeoutMillis = config.requestTimeoutMillis,
            configure = { parameter("search", keyword) },
        ).getOrThrow()

        val entries = parseSearchResults(html)
            .sortedByDescending { it.languageCount * 100L + it.downloadCount.toLong() }
            .take(config.subtitleCatMaxDetails)
        if (entries.isEmpty()) return@runSuspendCatching emptyList()

        val semaphore = Semaphore(config.subtitleCatConcurrency.coerceIn(1, 3))
        coroutineScope {
            entries.mapIndexed { index, entry ->
                async {
                    semaphore.withPermit {
                        runSuspendCatching {
                            val detailUrl = resolveUrl(baseUrl, entry.detailPath)
                            if (!isSafeExternalHttpUrl(detailUrl, allowedDomain)) return@runSuspendCatching emptyList()
                            val detailHtml = fetchTextWithFallback(
                                url = detailUrl,
                                timeoutMillis = config.requestTimeoutMillis,
                            ).getOrNull() ?: return@runSuspendCatching emptyList()
                            parseDetailPage(
                                html = detailHtml,
                                entry = entry,
                                entryIndex = index,
                                pageBaseUrl = baseUrl,
                            )
                        }.getOrDefault(emptyList())
                    }
                }
            }.awaitAll().flatten()
        }
    }

    override suspend fun download(
        candidate: OnlineSubtitleCandidate,
        config: OnlineSubtitlePrefs,
    ): Result<ByteArray> {
        val primary = fetchBoundedBytes(
            http = http,
            url = candidate.downloadUrl,
            timeoutMillis = config.requestTimeoutMillis,
            requiredDomain = allowedDomain,
            configure = { applyBrowserHeaders() },
        )
        if (primary.isSuccess) return primary

        val altUrl = alternateWwwUrl(candidate.downloadUrl) ?: return primary
        return fetchBoundedBytes(
            http = http,
            url = altUrl,
            timeoutMillis = config.requestTimeoutMillis,
            requiredDomain = allowedDomain,
            configure = { applyBrowserHeaders() },
        )
    }

    private suspend fun fetchTextWithFallback(
        url: String,
        timeoutMillis: Long,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Result<String> {
        val first = fetchTextOnce(url, timeoutMillis, configure)
        if (first.isSuccess) return first
        val err = first.exceptionOrNull()
        if (err is AntiBotChallengeException) return first

        val altUrl = alternateWwwUrl(url) ?: return first
        return fetchTextOnce(altUrl, timeoutMillis, configure)
    }

    private suspend fun fetchTextOnce(
        url: String,
        timeoutMillis: Long,
        configure: HttpRequestBuilder.() -> Unit,
    ): Result<String> = runSuspendCatching {
        if (!isSafeExternalHttpUrl(url, allowedDomain)) {
            throw IllegalArgumentException("Blocked unsafe SubtitleCat URL")
        }
        val body = withTimeoutOrNull(timeoutMillis) {
            var currentUrl = url
            var redirects = 0
            while (true) {
                if (!isSafeExternalHttpUrl(currentUrl, allowedDomain)) {
                    throw IllegalStateException("Blocked unsafe SubtitleCat redirect")
                }
                var nextUrl: String? = null
                val hopText: String? = http.prepareGet(currentUrl) {
                    applyBrowserHeaders()
                    if (redirects == 0) configure()
                }.execute { response ->
                    val finalUrl = response.request.url.toString()
                    if (!isSafeExternalHttpUrl(finalUrl, allowedDomain)) {
                        throw IllegalStateException("Blocked unsafe SubtitleCat redirect")
                    }
                    val cfMitigated = response.headers["cf-mitigated"]
                    val code = response.status.value
                    if (code in REDIRECT_STATUS_CODES) {
                        val loc = response.headers[HttpHeaders.Location]?.trim()
                        if (!loc.isNullOrEmpty() && redirects < MAX_SUBTITLECAT_REDIRECTS) {
                            nextUrl = resolveUrl(finalUrl, loc)
                            return@execute null
                        }
                        throw IllegalStateException("Too many SubtitleCat redirects")
                    }
                    val bytes = readBoundedBytes(response, maxBytes = MAX_ONLINE_SEARCH_TEXT_BYTES)
                        ?: throw IllegalStateException("SubtitleCat HTML exceeds size limit")
                    val text = bytes.decodeToString()
                    if (isBlockedResponse(response.status, cfMitigated, text)) {
                        throw AntiBotChallengeException("Blocked by anti-bot protection (HTTP $code)")
                    }
                    if (!response.status.isSuccess()) {
                        throw IllegalStateException("HTTP $code")
                    }
                    text
                }
                if (hopText != null) return@withTimeoutOrNull hopText
                currentUrl = nextUrl ?: throw IllegalStateException("Invalid SubtitleCat redirect")
                redirects++
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException("SubtitleCat redirect loop")
        } ?: throw IllegalStateException("SubtitleCat request timed out")
        body
    }

    private fun HttpRequestBuilder.applyBrowserHeaders() {
        header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9,zh-TW;q=0.8,en;q=0.7")
    }

    private fun isBlockedResponse(status: HttpStatusCode, cfMitigated: String?, body: String): Boolean {
        if (!cfMitigated.isNullOrBlank()) return true
        if (status == HttpStatusCode.Forbidden || status == HttpStatusCode.TooManyRequests) return true
        if (status == HttpStatusCode.ServiceUnavailable && ("Just a moment" in body || "challenge-platform" in body)) {
            return true
        }
        return "cf-browser-verification" in body || "challenge-platform" in body
    }

    internal fun parseSearchResults(html: String): List<SearchEntry> {
        val results = ArrayList<SearchEntry>()
        val seenPaths = HashSet<String>()
        val rows = extractTagBlocks(html, "tr")
        if (rows.isNotEmpty()) {
            for (rowHtml in rows) {
                val anchor = extractAnchors(rowHtml).firstOrNull { isDetailLinkHref(it.href) } ?: continue
                val path = anchor.href
                if (!seenPaths.add(path)) continue
                val title = stripHtml(anchor.innerHtml).ifBlank { path.substringAfterLast('/') }
                val plainRow = stripHtml(rowHtml)
                val langCount = LANG_COUNT_REGEX.find(plainRow)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val dlCount = DOWNLOAD_COUNT_REGEX.find(plainRow)
                    ?.groupValues?.get(1)
                    ?.replace(",", "")
                    ?.toIntOrNull() ?: 0
                results += SearchEntry(
                    detailPath = path,
                    title = title,
                    languageCount = langCount,
                    downloadCount = dlCount,
                )
            }
        }
        if (results.isEmpty()) {
            for (anchor in extractAnchors(html)) {
                if (!isDetailLinkHref(anchor.href)) continue
                val path = anchor.href
                if (!seenPaths.add(path)) continue
                val title = stripHtml(anchor.innerHtml).ifBlank { path.substringAfterLast('/') }
                results += SearchEntry(detailPath = path, title = title, languageCount = 0, downloadCount = 0)
            }
        }
        return results
    }

    internal fun parseDetailPage(
        html: String,
        entry: SearchEntry,
        entryIndex: Int,
        pageBaseUrl: String,
    ): List<OnlineSubtitleCandidate> {
        val out = ArrayList<OnlineSubtitleCandidate>()
        val seenUrls = HashSet<String>()
        val links = extractAnchors(html)
        for ((linkIdx, anchor) in links.withIndex()) {
            val href = anchor.href
            val ext = href.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
            if (ext !in SUPPORTED_ONLINE_SUBTITLE_FORMATS) continue
            val fullUrl = resolveUrl(pageBaseUrl, href)
            if (!isSafeExternalHttpUrl(fullUrl, allowedDomain)) continue
            if (!seenUrls.add(fullUrl)) continue

            val contextStart = maxOf(0, anchor.startOffset - 220)
            val contextEnd = minOf(html.length, anchor.endOffset + 120)
            val context = html.substring(contextStart, contextEnd)
            val linkText = stripHtml(anchor.innerHtml)
            val langTag = detectLanguageTag(href, linkText, context)
            if (langTag != null && langTag !in ALLOWED_LANGUAGES) continue

            val isMachineTranslated = detectMachineTranslated(href, context, linkText)
            val displayName = buildCandidateTitle(entry.title, langTag, ext)

            out += OnlineSubtitleCandidate(
                id = "subcat:$entryIndex:$linkIdx",
                source = OnlineSubtitleSource.SUBTITLECAT,
                title = displayName,
                downloadUrl = fullUrl,
                format = ext,
                languageTag = langTag,
                isMachineTranslated = isMachineTranslated,
                downloadCount = entry.downloadCount.takeIf { it > 0 },
            )
        }
        return out
    }

    private fun detectLanguageTag(href: String, linkText: String, context: String): String? {
        val combined = "$href $linkText $context".lowercase()
        return when {
            "zh-cn" in combined || "zh_cn" in combined || "simplified" in combined || "简体" in combined -> "zh-CN"
            "zh-tw" in combined || "zh_tw" in combined || "zh-hk" in combined || "traditional" in combined || "繁体" in combined || "繁體" in combined -> "zh-TW"
            "-zh." in combined || "_zh." in combined || "chinese" in combined -> "zh"
            "-ja." in combined || "_ja." in combined || "-jp." in combined || "japanese" in combined -> "ja"
            "-en." in combined || "_en." in combined || "english" in combined || "original" in combined -> "en"
            else -> null
        }
    }

    private fun detectMachineTranslated(href: String, context: String, linkText: String): Boolean {
        val lowerHref = href.lowercase()
        val lowerContext = context.lowercase()
        val lowerText = linkText.lowercase()
        if ("translate" in lowerContext || "auto-translated" in lowerContext || "machine" in lowerContext) {
            return true
        }
        if ("translate" in lowerText && "download" !in lowerText) {
            return true
        }
        // SubtitleCat translated files frequently carry -zh-CN / -zh-TW suffixes generated from source
        return ("-zh-cn." in lowerHref || "-zh-tw." in lowerHref) && "sub-single" in lowerContext && "green" !in lowerContext
    }

    private fun buildCandidateTitle(baseTitle: String, langTag: String?, ext: String): String {
        val cleanBase = baseTitle.trim()
            .removeSuffix(".$ext")
            .ifBlank { "subtitle" }
        val langSuffix = when (langTag) {
            "zh-CN" -> "[zh-CN]"
            "zh-TW" -> "[zh-TW]"
            "zh" -> "[zh]"
            "ja" -> "[ja]"
            "en" -> "[en]"
            else -> ""
        }
        return if (langSuffix.isEmpty()) "$cleanBase.$ext" else "$cleanBase $langSuffix.$ext"
    }

    private fun resolveUrl(base: String, href: String): String {
        val trimmed = href.replace("&amp;", "&").trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            val scheme = base.substringBefore("://", "https")
            return "$scheme:$trimmed"
        }
        val cleanBase = base.trimEnd('/')
        return if (trimmed.startsWith('/')) "$cleanBase$trimmed" else "$cleanBase/$trimmed"
    }

    private data class HtmlAnchor(
        val href: String,
        val innerHtml: String,
        val startOffset: Int,
        val endOffset: Int,
    )

    private fun isDetailLinkHref(href: String): Boolean {
        val clean = href.substringBefore('#').substringBefore('?').lowercase()
        val hasSubs = clean.startsWith("/subs/") || clean.startsWith("subs/") || "/subs/" in clean
        return hasSubs && (clean.endsWith(".html") || clean.endsWith(".htm"))
    }

    /** 线性提取指定标签内容，替代跨行 `(.*?)` 正则，避免 Kotlin/Native (iOS) 512 KiB 线程栈回溯溢出。 */
    private fun extractTagBlocks(html: String, tag: String): List<String> {
        val openNeedle = "<$tag"
        val closeNeedle = "</$tag>"
        val out = ArrayList<String>()
        var cursor = 0
        while (cursor < html.length) {
            val openStart = html.indexOf(openNeedle, cursor, ignoreCase = true)
            if (openStart < 0) break
            val nextIdx = openStart + openNeedle.length
            if (nextIdx < html.length && html[nextIdx].isLetterOrDigit()) {
                cursor = nextIdx
                continue
            }
            val openEnd = html.indexOf('>', nextIdx)
            if (openEnd < 0) break
            val closeStart = html.indexOf(closeNeedle, openEnd + 1, ignoreCase = true)
            if (closeStart < 0) break
            val sliceLen = closeStart - (openEnd + 1)
            if (sliceLen in 1..MAX_HTML_SLICE_CHARS) {
                out += html.substring(openEnd + 1, closeStart)
            }
            cursor = closeStart + closeNeedle.length
        }
        return out
    }

    private fun extractAnchors(html: String): List<HtmlAnchor> {
        val out = ArrayList<HtmlAnchor>()
        var cursor = 0
        while (cursor < html.length) {
            val openStart = html.indexOf("<a", cursor, ignoreCase = true)
            if (openStart < 0) break
            val afterTag = openStart + 2
            if (afterTag >= html.length || (!html[afterTag].isWhitespace() && html[afterTag] != '>')) {
                cursor = afterTag
                continue
            }
            val openEnd = html.indexOf('>', afterTag)
            if (openEnd < 0) break
            val closeStart = html.indexOf("</a>", openEnd + 1, ignoreCase = true)
            if (closeStart < 0) break
            val tagHeader = html.substring(openStart, openEnd + 1)
            val href = extractHrefAttribute(tagHeader)
            val bodyLen = closeStart - (openEnd + 1)
            if (!href.isNullOrEmpty() && bodyLen in 0..MAX_HTML_SLICE_CHARS) {
                out += HtmlAnchor(
                    href = href.replace("&amp;", "&").trim(),
                    innerHtml = html.substring(openEnd + 1, closeStart),
                    startOffset = openStart,
                    endOffset = closeStart + 4,
                )
            }
            cursor = closeStart + 4
        }
        return out
    }

    private fun extractHrefAttribute(tagHeader: String): String? {
        var searchFrom = 0
        while (searchFrom < tagHeader.length) {
            val hrefIdx = tagHeader.indexOf("href", searchFrom, ignoreCase = true)
            if (hrefIdx < 0) return null
            val prevOk = hrefIdx == 0 || tagHeader[hrefIdx - 1].isWhitespace() || tagHeader[hrefIdx - 1] == '"' || tagHeader[hrefIdx - 1] == '\''
            if (!prevOk) {
                searchFrom = hrefIdx + 4
                continue
            }
            var i = hrefIdx + 4
            while (i < tagHeader.length && tagHeader[i].isWhitespace()) i++
            if (i >= tagHeader.length || tagHeader[i] != '=') {
                searchFrom = hrefIdx + 4
                continue
            }
            i++
            while (i < tagHeader.length && tagHeader[i].isWhitespace()) i++
            if (i >= tagHeader.length) return null
            val quote = tagHeader[i]
            if (quote != '"' && quote != '\'') {
                searchFrom = i
                continue
            }
            val end = tagHeader.indexOf(quote, i + 1)
            if (end < 0) return null
            return tagHeader.substring(i + 1, end).trim()
        }
        return null
    }

    private fun alternateWwwUrl(url: String): String? = when {
        url.startsWith("https://www.subtitlecat.com/", ignoreCase = true) ->
            "https://subtitlecat.com/" + url.substring("https://www.subtitlecat.com/".length)
        url.startsWith("https://subtitlecat.com/", ignoreCase = true) ->
            "https://www.subtitlecat.com/" + url.substring("https://subtitlecat.com/".length)
        else -> null
    }

    private fun stripHtml(raw: String): String = raw
        .replace(HTML_TAG_REGEX, " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    internal data class SearchEntry(
        val detailPath: String,
        val title: String,
        val languageCount: Int,
        val downloadCount: Int,
    )

    private class AntiBotChallengeException(message: String) : IllegalStateException(message)

    companion object {
        const val DEFAULT_BASE_URL = "https://www.subtitlecat.com"
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val ALLOWED_LANGUAGES = setOf("zh-CN", "zh-TW", "zh", "ja", "en")
        private const val MAX_HTML_SLICE_CHARS = 16 * 1024
        private const val MAX_SUBTITLECAT_REDIRECTS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        private val LANG_COUNT_REGEX = Regex("""([0-9]+)\s*languages?""", RegexOption.IGNORE_CASE)
        private val DOWNLOAD_COUNT_REGEX = Regex("""([0-9,]+)\s*downloads?""", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}
