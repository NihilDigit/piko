package dev.piko.shared.media.subtitle

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_ONLINE_SUBTITLE_BYTES = 8 * 1024 * 1024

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
    configure: HttpRequestBuilder.() -> Unit = {},
): Result<ByteArray> = runSuspendCatching {
    val result = withTimeoutOrNull(timeoutMillis) {
        http.prepareGet(url, configure).execute { response ->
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
