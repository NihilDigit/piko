package dev.piko.shared.media.subtitle

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XunleiSubtitleProviderTest {
    @Test
    fun parsesXunleiCandidatesWithGcidMatchAndDuration() = runBlocking {
        var capturedGcid: String? = null
        var capturedName: String? = null
        val engine = MockEngine { request ->
            val url = request.url.toString()
            if (url.startsWith(XunleiSubtitleProvider.DEFAULT_ENDPOINT)) {
                capturedGcid = request.url.parameters["gcid"]
                capturedName = request.url.parameters["name"]
                respond(
                    content = """
                        {
                          "code": 0,
                          "data": [
                            {
                              "scid": "s1",
                              "s_name": "ABP-123.简体中文.srt",
                              "ext": "srt",
                              "url": "https://sub.example.com/abp123.srt",
                              "duration": 7200500,
                              "gcid": "ABCDEF123456",
                              "languages": ["zh-CN"]
                            },
                            {
                              "scid": "s2",
                              "s_name": "ABP-123.bin",
                              "ext": "sup",
                              "url": "https://sub.example.com/abp123.sup",
                              "duration": 7200000
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond(
                    content = "1\n00:00:01,000 --> 00:00:02,000\nHello\n",
                    status = HttpStatusCode.OK,
                )
            }
        }

        val provider = XunleiSubtitleProvider(HttpClient(engine))
        val query = OnlineSubtitleQuery(
            rawFileName = "ABP-123.mp4",
            keyword = "ABP-123",
            extractedCode = "ABP-123",
            gcid = "abcdef123456",
            durationMillis = 7200000L,
        )
        val result = provider.search(query, OnlineSubtitlePrefs.DEFAULT).getOrThrow()

        assertEquals("abcdef123456", capturedGcid)
        assertEquals("ABP-123", capturedName)
        assertEquals(1, result.size, "Binary .sup should be filtered out")
        val item = result.single()
        assertEquals("ABP-123.简体中文.srt", item.title)
        assertEquals("srt", item.format)
        assertEquals("zh-CN", item.languageTag)
        assertEquals(7200500L, item.durationMillis)
        assertTrue(item.matchedByGcid)
        assertFalse(item.isMachineTranslated)
    }
}
