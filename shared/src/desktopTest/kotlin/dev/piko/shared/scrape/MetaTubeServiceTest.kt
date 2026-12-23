package dev.piko.shared.scrape

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.naming.parseMediaName
import dev.piko.shared.smoke.MemoryPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** MetaTube 的接口用 MockEngine 顶替，不连任何真实服务。 */
class MetaTubeServiceTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())

    private fun engine(token: String = "secret") = MockEngine { request ->
        requests += request.url.encodedPath + "?" + request.url.encodedQuery
        if (request.url.encodedPath != "/v1/providers" && request.headers[HttpHeaders.Authorization] != "Bearer $token") {
            return@MockEngine respond("""{"error":{"code":401,"message":"unauthorized"}}""", HttpStatusCode.Unauthorized, json)
        }
        when (request.url.encodedPath) {
            "/v1/providers" -> respond("""{"data":{"actor_providers":{"A":"x"},"movie_providers":{"A":"x","B":"y"}}}""", headers = json)
            "/v1/db/version" -> respond("""{"data":{"version":"1"}}""", headers = json)
            "/v1/movies/search" -> when (request.url.parameters["q"]) {
                "ABC-123" -> respond(
                    """{"data":[{"id":"x1","number":"XYZ-999","title":"别的片子","provider":"A"},{"id":"a1","number":"abc-123","title":"查到的片名","provider":"A"}]}""",
                    headers = json,
                )
                "XYZ-456" -> respond("""{"data":[{"id":"z1","number":"XYZ-456","title":"","provider":"B"}]}""", headers = json)
                "092415_001" -> respond("""{"data":[{"id":"p1","number":"092415_001","title":"一本道的片名","provider":"C"}]}""", headers = json)
                // FC2 与 FC2PPVDB 两个数据源只认 number.Trim 之后的写法，回来的番号也是这样写的
                "FC2-1234567" -> respond("""{"data":[{"id":"1234567","number":"FC2-1234567","title":"FC2 的片名","provider":"FC2"}]}""", headers = json)
                // 真实服务端哪里都查不到时回 404，不是空表
                else -> respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, json)
            }
            "/v1/movies/B/z1" -> respond("""{"data":{"id":"z1","number":"XYZ-456","title":"详情里的片名","provider":"B"}}""", headers = json)
            else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
        }
    }

    private fun service(url: String = "http://metatube.test", token: String = "secret") = MetaTubeService(
        MemoryPreferences().apply { metaTubeUrlFlow.value = url; metaTubeTokenFlow.value = token },
    ) { HttpClient(engine()) }

    private fun av(name: String) = parseMediaName(name).av!!

    @Test
    fun `titles come from results whose code matches and are cached per code`() = runBlocking<Unit> {
        val service = service()
        val infos = listOf(
            av("abc00123.mp4"), av("XYZ-456.mp4"), av("1pon-092415_001.mp4"), av("NONE-001.mp4"), av("ABC-123-C.mp4"), av("fc2ppv_1234567_1.mp4"),
        )
        val first = service.titles(infos)
        assertEquals(
            mapOf("ABC-123" to "查到的片名", "XYZ-456" to "详情里的片名", "1PON-092415_001" to "一本道的片名", "FC2-PPV-1234567" to "FC2 的片名"),
            first.titles,
            "queries=$requests, dated=${infos[2]}",
        )
        assertEquals(0, first.failed)
        val count = requests.size
        assertEquals(first.titles, service.titles(infos).titles)
        assertEquals(count, requests.size, "查过的番号（含查不到的）不再发请求")
    }

    @Test
    fun `nothing is asked when no address is set`() = runBlocking<Unit> {
        val result = service(url = "").titles(listOf(av("ABC-123.mp4")))
        assertEquals(emptyMap(), result.titles)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a wrong token is told apart from an unreachable server`() = runBlocking<Unit> {
        val service = service()
        assertEquals(MetaTubeCheck(movieProviders = 2, tokenAccepted = true), service.check("http://metatube.test/", "secret").getOrThrow())
        assertEquals(false, service.check("http://metatube.test", "wrong").getOrThrow().tokenAccepted)
        // 令牌不对时查片名算出错，不缓存，改对之后能查到
        val failed = service(token = "wrong").titles(listOf(av("ABC-123.mp4")))
        assertEquals(1, failed.failed)
    }

    @Test
    fun `a slow server fails instead of hanging`() = runBlocking<Unit> {
        val slow = MockEngine {
            delay(5_000)
            respond("{}", headers = json)
        }
        val result = MetaTubeClient(HttpClient(slow), "http://metatube.test", "", timeoutMillis = 100).search("ABC-123")
        assertIs<MetaTubeTimeoutException>(result.exceptionOrNull())
    }

    @Test
    fun `in-flight requests coalesce across callers survive first caller cancellation and persist found titles only`() = runBlocking<Unit> {
        val store = object : PikoCacheStore {
            val map = HashMap<String, String>()
            override suspend fun read(key: String): String? = synchronized(map) { map[key] }
            override suspend fun write(key: String, content: String) = synchronized(map) { map[key] = content }
            override suspend fun delete(key: String) { synchronized(map) { map.remove(key) } }
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val searchCalls = AtomicInteger()
        val gatedEngine = MockEngine { request ->
            when (request.url.parameters["q"]) {
                "ABC-123" -> {
                    searchCalls.incrementAndGet()
                    entered.complete(Unit)
                    release.await()
                    respond("""{"data":[{"id":"a1","number":"ABC-123","title":"持久化片名","provider":"A"}]}""", headers = json)
                }
                else -> respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "http://metatube.test"
            metaTubeTokenFlow.value = "secret"
        }
        val firstService = MetaTubeService(prefs, cacheStore = store, saveDelayMillis = 10L) { HttpClient(gatedEngine) }
        val caller1 = async { firstService.titles(listOf(av("ABC-123.mp4"))) }
        entered.await()
        val caller2 = async { firstService.titles(listOf(av("ABC-123.mp4"), av("NONE-001.mp4"))) }
        delay(20)
        caller1.cancel()
        release.complete(Unit)

        val secondResult = caller2.await()
        assertEquals(mapOf("ABC-123" to "持久化片名"), secondResult.titles)
        assertEquals(1, searchCalls.get(), "并发查同一番号应单飞合并，且首个调用方取消不中断共享请求")
        firstService.flushPendingSave()

        // 新进程重建服务：已查到的非空片名直接从磁盘命中（0 网络请求），未查到的 NONE-001 未落盘会重新查询
        val secondCalls = AtomicInteger()
        val secondService = MetaTubeService(prefs, cacheStore = store) {
            HttpClient(MockEngine { req ->
                secondCalls.incrementAndGet()
                respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, json)
            })
        }
        assertEquals(mapOf("ABC-123" to "持久化片名"), secondService.titles(listOf(av("ABC-123.mp4"))).titles)
        assertEquals(0, secondCalls.get(), "持久化过的非空片名跨进程零网络命中")
        val storedJson = store.read(MetaTubeService.CACHE_FILE_KEY).orEmpty()
        assertFalse("NONE-001" in storedJson, "未查到的番号不得写入磁盘缓存")
    }

    @Test
    fun `workMetadata fetches rich fields coalesces concurrent callers and warms title cache`() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val detailCalls = AtomicInteger()
        val richEngine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/movies/search" -> respond(
                    """{"data":[{"id":"a1","number":"ABC-123","title":"简略标题","provider":"A","cover_url":"https://img/cover.jpg"}]}""",
                    headers = json,
                )
                "/v1/movies/A/a1" -> {
                    detailCalls.incrementAndGet()
                    entered.complete(Unit)
                    release.await()
                    respond(
                        """{"data":{"id":"a1","number":"ABC-123","title":"完整片名","provider":"A","cover_url":"https://img/cover.jpg","big_cover_url":"https://img/backdrop.jpg","thumb_url":"https://img/poster.jpg","release_date":"2025-01-15","summary":"详细剧情简介","actors":["演员甲","演员乙"],"genres":["标签一","标签二"],"maker":"厂牌X","series":"系列Y"}}""",
                        headers = json,
                    )
                }
                else -> respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "http://metatube.test"
            metaTubeTokenFlow.value = "secret"
        }
        val service = MetaTubeService(prefs) { HttpClient(richEngine) }

        val first = async { service.workMetadata("abc00123") }
        entered.await()
        val second = async { service.workMetadata("ABC-123") }
        delay(20)
        first.cancel()
        release.complete(Unit)

        val meta = second.await().getOrThrow()!!
        assertEquals("av:ABC-123", meta.canonicalKey)
        assertEquals("完整片名", meta.title)
        assertEquals("http://metatube.test/v1/images/primary/A/a1", meta.posterUrl)
        assertEquals("http://metatube.test/v1/images/backdrop/A/a1", meta.backdropUrl)
        assertEquals("2025-01-15", meta.releaseDate)
        assertEquals("详细剧情简介", meta.overview)
        assertEquals(listOf("演员甲", "演员乙"), meta.actors)
        assertEquals(listOf("标签一", "标签二"), meta.tags)
        assertEquals("厂牌X", meta.studio)
        assertEquals("系列Y", meta.series)
        assertEquals(1, detailCalls.get(), "并发 workMetadata 请求应单飞合并且不因首个调用方取消而中断")

        // Repeated call hits in-memory metadata cache; titles() hits warmed title cache with zero extra requests.
        assertEquals(meta, service.workMetadata("ABC-123").getOrThrow())
        assertEquals(mapOf("ABC-123" to "完整片名"), service.titles(listOf(av("ABC-123.mp4"))).titles)
        assertEquals(1, detailCalls.get())
    }

    @Test
    fun `FC2 search passes fallback=true and builds MetaTube image proxy URLs`() = runBlocking<Unit> {
        val seenFallback = mutableListOf<String?>()
        val fc2Engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/movies/search" -> {
                    seenFallback.add(req.url.parameters["fallback"])
                    if (req.url.parameters["q"] == "FC2-1234567" && req.url.parameters["fallback"] == "true") {
                        respond(
                            """{"data":[{"id":"1234567","number":"FC2-1234567","title":"FC2 素人作品","provider":"FC2","cover_url":"https://fc2.blocked/cover.jpg"}]}""",
                            headers = json,
                        )
                    } else {
                        respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, json)
                    }
                }
                "/v1/movies/FC2/1234567" -> respond(
                    """{"data":{"id":"1234567","number":"FC2-1234567","title":"FC2 素人作品 完整标题","provider":"FC2","cover_url":"https://fc2.blocked/cover.jpg","release_date":"2025-02-01","maker":"FC2 卖家"}}""",
                    headers = json,
                )
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "http://metatube.test/"
            metaTubeTokenFlow.value = "secret"
        }
        val service = MetaTubeService(prefs) { HttpClient(fc2Engine) }

        val meta = service.workMetadata("FC2-PPV-1234567").getOrThrow()!!
        assertEquals(listOf<String?>("true"), seenFallback)
        assertEquals("av:FC2-PPV-1234567", meta.canonicalKey)
        assertEquals("FC2 素人作品 完整标题", meta.title)
        assertEquals("http://metatube.test/v1/images/primary/FC2/1234567", meta.posterUrl)
        assertEquals("http://metatube.test/v1/images/backdrop/FC2/1234567", meta.backdropUrl)
        assertEquals("FC2 卖家", meta.studio)
    }

    @Test
    fun `handles Go null slices and zero release_date from MetaTube server`() = runBlocking<Unit> {
        val nullFieldEngine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/movies/search" -> respond(
                    """{"data":[{"id":"2519228","number":"FC2-2519228","title":"作品标题","provider":"FC2DB","cover_url":"https://img.fc2db.net/2519228.webp","actors":null,"release_date":"0001-01-01T00:00:00Z"}]}""",
                    headers = json,
                )
                "/v1/movies/FC2DB/2519228" -> respond(
                    """{"data":{"id":"2519228","number":"FC2-2519228","title":"作品标题","summary":null,"provider":"FC2DB","actors":null,"genres":null,"thumb_url":"https://img.fc2db.net/2519228.webp","cover_url":"https://img.fc2db.net/2519228.webp","maker":"KING POWER D","score":0,"runtime":0,"release_date":"0001-01-01T00:00:00Z"}}""",
                    headers = json,
                )
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "https://metatube-server.hf.space/"
        }
        val service = MetaTubeService(prefs) { HttpClient(nullFieldEngine) }

        val meta = service.workMetadata("FC2-PPV-2519228").getOrThrow()!!
        assertEquals("av:FC2-PPV-2519228", meta.canonicalKey)
        assertEquals("作品标题", meta.title)
        assertEquals(null, meta.releaseDate, "Go zero time 0001-01-01T00:00:00Z should normalize to null")
        assertEquals(emptyList(), meta.actors)
        assertEquals(emptyList(), meta.tags)
        assertEquals("https://metatube-server.hf.space/v1/images/primary/FC2DB/2519228", meta.posterUrl)
    }

    @Test
    fun `normalizes ISO midnight release_date to YYYY-MM-DD`() = runBlocking<Unit> {
        val isoEngine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/movies/search" -> respond(
                    """{"data":[{"id":"3121790","number":"FC2-3121790","title":"地上波ドラマ女優","provider":"FC2DB","release_date":"2022-11-03T00:00:00Z"}]}""",
                    headers = json,
                )
                "/v1/movies/FC2DB/3121790" -> respond(
                    """{"data":{"id":"3121790","number":"FC2-3121790","title":"地上波ドラマ女優","provider":"FC2DB","maker":"KING POWER D","release_date":"2022-11-03T00:00:00Z"}}""",
                    headers = json,
                )
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, json)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "https://metatube-server.hf.space"
        }
        val service = MetaTubeService(prefs) { HttpClient(isoEngine) }

        val meta = service.workMetadata("FC2-PPV-3121790").getOrThrow()!!
        assertEquals("2022-11-03", meta.releaseDate)
        assertEquals("KING POWER D", meta.studio)
    }
}
