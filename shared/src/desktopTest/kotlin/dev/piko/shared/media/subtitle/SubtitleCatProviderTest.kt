package dev.piko.shared.media.subtitle

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubtitleCatProviderTest {
    @Test
    fun parsesSearchAndDetailPagesCapsConcurrencyAndRetriesAlternateHost() = runBlocking {
        val currentConcurrency = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)

        val searchHtml = buildString {
            append("<table>")
            for (i in 1..5) {
                append("<tr><td><a href=\"/subs/$i/ABP-123-$i.html\">ABP-123-$i</a></td>")
                append("<td>12 languages</td><td>${100 + i} downloads</td></tr>")
            }
            append("</table>")
        }

        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                url.contains("index.php") -> {
                    respond(
                        content = searchHtml,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
                url.startsWith("https://www.subtitlecat.com/subs/1/") -> {
                    // Simulate failed primary host on detail 1 to verify host-switch fallback
                    respond(content = "Bad Gateway", status = HttpStatusCode.BadGateway)
                }
                url.startsWith("https://subtitlecat.com/subs/1/") -> {
                    respond(
                        content = """
                            <div class="sub-single green">
                              <span>Chinese (Simplified)</span>
                              <a href="/subs/1/ABP-123-zh-CN.srt">Download</a>
                            </div>
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
                url.contains("/subs/") -> {
                    val active = currentConcurrency.incrementAndGet()
                    maxObservedConcurrency.updateAndGet { prev -> maxOf(prev, active) }
                    delay(40L)
                    currentConcurrency.decrementAndGet()
                    respond(
                        content = """
                            <div class="sub-single">
                              <span>Chinese (Traditional)</span>
                              <a href="/subs/2/ABP-123-zh-TW.srt">Translate</a>
                            </div>
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/html"),
                    )
                }
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }

        val provider = SubtitleCatProvider(HttpClient(engine))
        val prefs = OnlineSubtitlePrefs(subtitleCatMaxDetails = 5, subtitleCatConcurrency = 2)
        val result = provider.search(
            OnlineSubtitleQuery(rawFileName = "ABP-123.mp4", keyword = "ABP-123", extractedCode = "ABP-123"),
            prefs,
        ).getOrThrow()

        assertTrue(result.any { it.languageTag == "zh-CN" }, "Detail 1 fallback to non-www host should succeed")
        assertTrue(maxObservedConcurrency.get() <= 2, "Detail concurrency exceeded cap: ${maxObservedConcurrency.get()}")
        assertEquals(5, result.size)
    }

    @Test
    fun returnsFailureGracefullyOnCloudflare403() = runBlocking {
        val engine = MockEngine {
            respond(
                content = "Just a moment...",
                status = HttpStatusCode.Forbidden,
                headers = headersOf("cf-mitigated", "challenge"),
            )
        }
        val provider = SubtitleCatProvider(HttpClient(engine))
        val res = provider.search(
            OnlineSubtitleQuery(rawFileName = "ABP-123.mp4", keyword = "ABP-123", extractedCode = "ABP-123"),
            OnlineSubtitlePrefs.DEFAULT,
        )
        assertTrue(res.isFailure)
    }

    @Test
    fun rejectsOffDomainAndLoopbackUrlsInDetailAndDownload() = runBlocking {
        assertTrue(isSafeExternalHttpUrl("https://www.subtitlecat.com/subs/1/a.srt", "subtitlecat.com"))
        assertTrue(isSafeExternalHttpUrl("https://subtitlecat.com/subs/1/a.srt", "subtitlecat.com"))
        kotlin.test.assertFalse(isSafeExternalHttpUrl("https://evil.example.com/subs/1/a.srt", "subtitlecat.com"))
        kotlin.test.assertFalse(isSafeExternalHttpUrl("http://127.0.0.1:8080/subs/1/a.srt"))
        kotlin.test.assertFalse(isSafeExternalHttpUrl("http://localhost:9000/a.srt"))
        kotlin.test.assertFalse(isSafeExternalHttpUrl("http://192.168.1.10/a.srt"))
    }
}
