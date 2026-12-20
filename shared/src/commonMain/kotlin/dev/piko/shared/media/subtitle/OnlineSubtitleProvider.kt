package dev.piko.shared.media.subtitle

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.Url
import io.ktor.http.isSuccess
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
    if (host == "::1" || host == "0:0:0:0:0:0:0:1" || host == "::" || host == "0.0.0.0") {
        return false
    }
    if (':' in host) {
        val normalized = host.removePrefix("::ffff:")
        if (normalized != host) return isSafePublicHost(normalized)
        if (host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")) return false
        if (host.startsWith("fc") || host.startsWith("fd")) return false
        return true
    }
    val ipv4Parts = host.split('.')
    if (ipv4Parts.size == 4 && ipv4Parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
        val octets = ipv4Parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        if (a == 0 || a == 10 || a == 127) return false
        if (a == 169 && b == 254) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 100 && b in 64..127) return false
        if (a >= 224) return false
    }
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
        http.prepareGet(url, configure).execute { response ->
            val finalUrl = response.request.url.toString()
            if (!isSafeExternalHttpUrl(finalUrl, requiredDomain)) {
                return@execute Result.failure<ByteArray>(
                    IllegalStateException("Blocked unsafe redirect target"),
                )
            }
            if (!response.status.isSuccess()) {
                return@execute Result.failure<ByteArray>(
                    IllegalStateException("HTTP ${response.status.value}"),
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
    }
    result ?: throw IllegalStateException("Request timed out")
}.mapCatching { inner -> inner.getOrThrow() }
