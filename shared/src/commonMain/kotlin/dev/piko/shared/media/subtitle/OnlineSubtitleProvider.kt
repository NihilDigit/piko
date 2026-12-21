package dev.piko.shared.media.subtitle

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_ONLINE_SUBTITLE_BYTES = 8 * 1024 * 1024
internal const val MAX_ONLINE_SEARCH_TEXT_BYTES = 2 * 1024 * 1024

internal val SUPPORTED_ONLINE_SUBTITLE_FORMATS = setOf("ass", "ssa", "srt", "vtt")

interface OnlineSubtitleProvider {
    val source: OnlineSubtitleSource

    suspend fun search(
        query: OnlineSubtitleQuery,
        config: OnlineSubtitlePrefs,
    ): Result<List<OnlineSubtitleCandidate>>

    suspend fun download(
        candidate: OnlineSubtitleCandidate,
        config: OnlineSubtitlePrefs,
    ): Result<ByteArray>
}

internal fun isSafePublicHost(rawHost: String): Boolean {
    val host = rawHost.trim().removeSurrounding("[", "]").lowercase().trimEnd('.')
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
        return false
    }
    if (':' in host) {
        val bytes = parseIpv6Bytes(host) ?: return false
        return isPublicIpv6(bytes)
    }
    // 拦截整数 IPv4（如 2130706433）、十六进制 IPv4（0x7f000001）、八进制/缩写 IPv4（0177.0.0.1 / 127.1）
    val parts = host.split('.')
    if (parts.all { isNumericIpv4Segment(it) }) {
        if (parts.size != 4) return false
        if (parts.any { it.length > 1 && it.startsWith('0') }) return false
        if (parts.any { !it.all(Char::isDigit) }) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return isPublicIpv4(octets[0], octets[1])
    }
    return true
}

private fun isNumericIpv4Segment(seg: String): Boolean {
    if (seg.isEmpty()) return false
    if (seg.startsWith("0x") || seg.startsWith("0X")) {
        return seg.length > 2 && seg.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
    return seg.all(Char::isDigit)
}

private fun isPublicIpv4(a: Int, b: Int): Boolean {
    if (a == 0 || a == 10 || a == 127) return false
    if (a == 169 && b == 254) return false
    if (a == 172 && b in 16..31) return false
    if (a == 192 && b == 168) return false
    if (a == 100 && b in 64..127) return false
    if (a >= 224) return false
    return true
}

private fun parseIpv6Bytes(raw: String): ByteArray? {
    val noZone = raw.substringBefore('%')
    val halves = noZone.split("::")
    if (halves.size > 2) return null
    val headTokens = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
    val tailTokens = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()

    fun expandIpv4Tail(tokens: List<String>): List<Int>? {
        val out = ArrayList<Int>(8)
        for ((idx, token) in tokens.withIndex()) {
            if ('.' in token) {
                if (idx != tokens.lastIndex) return null
                val v4 = token.split('.')
                if (v4.size != 4 || v4.any { it.isEmpty() || !it.all(Char::isDigit) || (it.length > 1 && it.startsWith('0')) }) return null
                val o = v4.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return null }
                out += (o[0] shl 8) or o[1]
                out += (o[2] shl 8) or o[3]
            } else {
                if (token.isEmpty() || token.length > 4) return null
                val v = token.toIntOrNull(16) ?: return null
                out += v
            }
        }
        return out
    }

    val head = expandIpv4Tail(headTokens) ?: return null
    val tail = expandIpv4Tail(tailTokens) ?: return null
    val words = IntArray(8)
    if (halves.size == 1) {
        if (head.size != 8) return null
        for (i in 0 until 8) words[i] = head[i]
    } else {
        if (head.size + tail.size >= 8) return null
        for (i in head.indices) words[i] = head[i]
        val tailStart = 8 - tail.size
        for (i in tail.indices) words[tailStart + i] = tail[i]
    }
    val bytes = ByteArray(16)
    for (i in 0 until 8) {
        bytes[i * 2] = ((words[i] ushr 8) and 0xFF).toByte()
        bytes[i * 2 + 1] = (words[i] and 0xFF).toByte()
    }
    return bytes
}

private fun isPublicIpv6(bytes: ByteArray): Boolean {
    // :: (unspecified) and ::1 (loopback)
    val prefix15Zero = (0 until 15).all { bytes[it].toInt() == 0 }
    if (prefix15Zero && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return false
    // IPv4-mapped ::ffff:0:0/96
    val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
        (bytes[10].toInt() and 0xFF) == 0xFF &&
        (bytes[11].toInt() and 0xFF) == 0xFF
    if (isV4Mapped) {
        return isPublicIpv4(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
    }
    // IPv4-compatible ::/96
    if ((0 until 12).all { bytes[it].toInt() == 0 }) {
        return isPublicIpv4(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
    }
    // NAT64 well-known prefix 64:ff9b::/96
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    val b3 = bytes[3].toInt() and 0xFF
    if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4 until 12).all { bytes[it].toInt() == 0 }) {
        return isPublicIpv4(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
    }
    // 6to4 2002::/16 (bytes 2..5 carry embedded IPv4)
    if (b0 == 0x20 && b1 == 0x02) {
        return isPublicIpv4(b2, b3)
    }
    // Unique local fc00::/7
    if ((b0 and 0xFE) == 0xFC) return false
    // Link-local fe80::/10
    if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
    // Multicast ff00::/8
    if (b0 == 0xFF) return false
    return true
}

internal fun isSafeExternalHttpUrl(url: String, requiredDomain: String? = null): Boolean {
    val parsed = runCatching { Url(url.trim()) }.getOrNull() ?: return false
    val scheme = parsed.protocol.name.lowercase()
    if (scheme != "https" && scheme != "http") return false
    val host = parsed.host.trim().removeSurrounding("[", "]").lowercase().trimEnd('.')
    if (!isSafePublicHost(host)) return false
    if (!requiredDomain.isNullOrBlank()) {
        val domain = requiredDomain.trim().lowercase().removePrefix("www.").trimEnd('.')
        if (host != domain && !host.endsWith(".$domain")) return false
    }
    return true
}

internal suspend fun readBoundedBytes(
    response: HttpResponse,
    maxBytes: Int = MAX_ONLINE_SUBTITLE_BYTES,
): ByteArray? {
    val contentLength = response.headers["Content-Length"]?.toLongOrNull()
    if (contentLength != null && contentLength > maxBytes.toLong()) {
        return null
    }
    val channel = response.bodyAsChannel()
    val chunks = ArrayList<ByteArray>()
    val buf = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val remaining = maxBytes - total
        if (remaining <= 0) {
            // Check if there is still more payload beyond maxBytes
            val extra = channel.readAvailable(buf, 0, 1)
            if (extra > 0) return null
            break
        }
        val toRead = minOf(buf.size, remaining)
        val n = channel.readAvailable(buf, 0, toRead)
        if (n <= 0) break
        chunks += buf.copyOf(n)
        total += n
    }
    if (total == 0) return ByteArray(0)
    val out = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(out, offset)
        offset += chunk.size
    }
    return out
}

internal suspend fun fetchBoundedBytes(
    http: HttpClient,
    url: String,
    timeoutMillis: Long,
    maxBytes: Int = MAX_ONLINE_SUBTITLE_BYTES,
    requiredDomain: String? = null,
    configure: HttpRequestBuilder.() -> Unit = {},
): Result<ByteArray> = runSuspendCatching {
    if (!isSafeExternalHttpUrl(url, requiredDomain)) {
        throw IllegalArgumentException("Blocked unsafe subtitle URL")
    }
    val result = withTimeoutOrNull(timeoutMillis) {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (!isSafeExternalHttpUrl(currentUrl, requiredDomain)) {
                return@withTimeoutOrNull Result.failure<ByteArray>(
                    IllegalStateException("Blocked unsafe redirect target"),
                )
            }
            var nextRedirectUrl: String? = null
            val hopResult: Result<ByteArray>? = http.prepareGet(currentUrl) {
                if (redirects == 0) configure()
            }.execute { response ->
                val finalUrl = response.request.url.toString()
                if (!isSafeExternalHttpUrl(finalUrl, requiredDomain)) {
                    return@execute Result.failure<ByteArray>(
                        IllegalStateException("Blocked unsafe redirect target"),
                    )
                }
                val code = response.status.value
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val loc = response.headers[HttpHeaders.Location]?.trim()
                    if (!loc.isNullOrEmpty() && redirects < MAX_SAFE_REDIRECTS) {
                        nextRedirectUrl = resolveRedirectUrl(finalUrl, loc)
                        return@execute null
                    }
                    return@execute Result.failure<ByteArray>(
                        IllegalStateException("Too many redirects"),
                    )
                }
                if (!response.status.isSuccess()) {
                    return@execute Result.failure<ByteArray>(
                        IllegalStateException("HTTP $code"),
                    )
                }
                val bytes = readBoundedBytes(response, maxBytes = maxBytes)
                    ?: return@execute Result.failure<ByteArray>(
                        IllegalStateException("Subtitle exceeds size limit"),
                    )
                if (bytes.isEmpty()) {
                    return@execute Result.failure<ByteArray>(
                        IllegalStateException("Empty subtitle response"),
                    )
                }
                Result.success(bytes)
            }
            if (hopResult != null) return@withTimeoutOrNull hopResult
            currentUrl = nextRedirectUrl ?: return@withTimeoutOrNull Result.failure(IllegalStateException("Invalid redirect"))
            redirects++
        }
        @Suppress("UNREACHABLE_CODE")
        Result.failure<ByteArray>(IllegalStateException("Redirect loop"))
    }
    result ?: throw IllegalStateException("Request timed out")
}.mapCatching { inner -> inner.getOrThrow() }

private const val MAX_SAFE_REDIRECTS = 5

private fun resolveRedirectUrl(baseUrl: String, location: String): String {
    if (location.startsWith("http://", ignoreCase = true) || location.startsWith("https://", ignoreCase = true)) {
        return location
    }
    return runCatching {
        URLBuilder(Url(baseUrl)).takeFrom(location).buildString()
    }.getOrDefault(location)
}
