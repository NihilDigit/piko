package dev.piko.shared.media.subtitle

import dev.piko.shared.media.player.JvmSubtitleTextTranscoder
import dev.piko.shared.media.player.OnlineSubtitleSearchState
import dev.piko.shared.media.player.SubtitleEncoding
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OnlineSubtitleServiceTest {
    @BeforeTest
    fun setUp() {
        SubtitleEncoding.install(JvmSubtitleTextTranscoder)
    }

    @Test
    fun emitsFastSourceAfterGracePeriodThenAppendsSlowSource() = runBlocking {
        val fastProvider = object : OnlineSubtitleProvider {
            override val source = OnlineSubtitleSource.XUNLEI
            override suspend fun search(query: OnlineSubtitleQuery, config: OnlineSubtitlePrefs) =
                Result.success(
                    listOf(
                        OnlineSubtitleCandidate(
                            id = "fast1",
                            source = OnlineSubtitleSource.XUNLEI,
                            title = "ABP-123.fast.srt",
                            downloadUrl = "https://fast.example.com/1.srt",
                            format = "srt",
                            languageTag = "zh-CN",
                        ),
                    ),
                )

            override suspend fun download(candidate: OnlineSubtitleCandidate, config: OnlineSubtitlePrefs) =
                Result.success("1\n00:00:01,000 --> 00:00:02,000\nFast subtitle\n".encodeToByteArray())
        }
        val slowProvider = object : OnlineSubtitleProvider {
            override val source = OnlineSubtitleSource.SUBTITLECAT
            override suspend fun search(query: OnlineSubtitleQuery, config: OnlineSubtitlePrefs): Result<List<OnlineSubtitleCandidate>> {
                delay(350L)
                return Result.success(
                    listOf(
                        OnlineSubtitleCandidate(
                            id = "slow1",
                            source = OnlineSubtitleSource.SUBTITLECAT,
                            title = "ABP-123.slow.srt",
                            downloadUrl = "https://slow.example.com/1.srt",
                            format = "srt",
                            languageTag = "zh-TW",
                        ),
                    ),
                )
            }

            override suspend fun download(candidate: OnlineSubtitleCandidate, config: OnlineSubtitlePrefs) =
                Result.failure<ByteArray>(IllegalStateException("unused"))
        }

        val service = OnlineSubtitleService(
            providers = listOf(fastProvider, slowProvider),
            newHttpClient = { HttpClient(MockEngine { respond("") }) },
        )
        val updates = service.search(
            query = OnlineSubtitleQuery("ABP-123.mp4", "ABP-123", "ABP-123"),
            searchSeq = 7L,
            prefsOverride = OnlineSubtitlePrefs(gracePeriodMillis = 80L, requestTimeoutMillis = 5_000L),
        ).toList()

        assertTrue(updates.size >= 3, "Expected pending, grace partial, and final complete updates: $updates")
        val partial = updates.first { !it.isComplete && it.candidates.isNotEmpty() }
        assertEquals(1, partial.candidates.size)
        assertEquals("fast1", partial.candidates.single().id)

        val final = updates.last()
        assertTrue(final.isComplete)
        assertEquals(2, final.candidates.size)
        assertEquals(7L, final.searchSeq)
    }

    @Test
    fun cachesValidatedDownloadAndDropsStaleSearchSequence() = runBlocking {
        var downloadCalls = 0
        val provider = object : OnlineSubtitleProvider {
            override val source = OnlineSubtitleSource.XUNLEI
            override suspend fun search(query: OnlineSubtitleQuery, config: OnlineSubtitlePrefs): Result<List<OnlineSubtitleCandidate>> {
                if (query.keyword == "OLD-001") {
                    delay(250L)
                }
                return Result.success(
                    listOf(
                        OnlineSubtitleCandidate(
                            id = query.keyword,
                            source = OnlineSubtitleSource.XUNLEI,
                            title = "${query.keyword}.srt",
                            downloadUrl = "https://example.com/${query.keyword}.srt",
                            format = "srt",
                            languageTag = "zh-CN",
                        ),
                    ),
                )
            }

            override suspend fun download(candidate: OnlineSubtitleCandidate, config: OnlineSubtitlePrefs): Result<ByteArray> {
                downloadCalls++
                return Result.success("1\n00:00:01,000 --> 00:00:02,000\n中文字幕测试内容\n".encodeToByteArray())
            }
        }

        val service = OnlineSubtitleService(
            providers = listOf(provider),
            newHttpClient = { HttpClient(MockEngine { respond("") }) },
        )
        val candidate = OnlineSubtitleCandidate(
            id = "c1",
            source = OnlineSubtitleSource.XUNLEI,
            title = "ABP-123.srt",
            downloadUrl = "https://example.com/ABP-123.srt",
            format = "srt",
            languageTag = "zh-CN",
        )
        assertIs<OnlineSubtitleDownloadResult.Success>(service.downloadAndValidate(candidate))
        assertIs<OnlineSubtitleDownloadResult.Success>(service.downloadAndValidate(candidate))
        assertEquals(1, downloadCalls, "Second download of same URL should hit in-memory LRU cache")

        val stateScope = CoroutineScope(SupervisorJob())
        try {
            val state = OnlineSubtitleSearchState(
                service = service,
                scope = stateScope,
                videoFileId = "f1",
                rawFileName = "OLD-001.mp4",
                gcid = null,
                durationMillis = 0L,
                debounceMillis = 10L,
            )
            // Immediately replace keyword with a faster search before OLD-001 completes
            state.onKeywordChanged("NEW-002")
            state.searchNow()
            delay(400L)
            assertFalse(state.isSearching)
            assertEquals(1, state.candidates.size)
            assertEquals("NEW-002", state.candidates.single().id)
        } finally {
            stateScope.cancel()
        }
    }
}
