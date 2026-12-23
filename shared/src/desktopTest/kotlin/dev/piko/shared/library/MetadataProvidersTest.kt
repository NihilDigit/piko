package dev.piko.shared.library

import dev.piko.shared.scrape.MetaTubeService
import dev.piko.shared.smoke.MemoryPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataProvidersTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun `NfoMetadataProvider parses Kodi movie nfo with entities CDATA and cross-provider aliases`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <!-- Exported by Jellyfin -->
            <movie>
                <title>千与千寻 &amp; 神隐</title>
                <originaltitle>千と千尋の神隠し</originaltitle>
                <plot><![CDATA[十岁少女千寻误入<神灵>世界的故事。]]></plot>
                <premiered>2001-07-20</premiered>
                <studio>吉卜力工作室</studio>
                <set><name>宫崎骏精选</name></set>
                <genre>动画</genre>
                <tag>奇幻</tag>
                <actor><name>柊瑠美</name></actor>
                <actor><name>入野自由</name></actor>
                <thumb aspect="poster">https://img/poster.jpg</thumb>
                <fanart><thumb>https://img/backdrop.jpg</thumb></fanart>
                <uniqueid type="tmdb" default="true">129</uniqueid>
                <uniqueid type="bgm">311</uniqueid>
                <uniqueid type="imdb">tt0245429</uniqueid>
            </movie>
        """.trimIndent()

        val provider = NfoMetadataProvider(clockMillis = { 123456L })
        val result = provider.parseNfo(xml).getOrThrow()
        val meta = result.metadata

        assertEquals("tmdb:movie:129", meta.canonicalKey)
        assertEquals("千与千寻 & 神隐", meta.title)
        assertEquals("千と千尋の神隠し", meta.originalTitle)
        assertEquals("十岁少女千寻误入<神灵>世界的故事。", meta.overview)
        assertEquals("2001-07-20", meta.releaseDate)
        assertEquals(2001, meta.releaseYear)
        assertEquals("吉卜力工作室", meta.studio)
        assertEquals("宫崎骏精选", meta.series)
        assertEquals(listOf("柊瑠美", "入野自由"), meta.actors)
        assertEquals(listOf("动画", "奇幻"), meta.tags)
        assertEquals("https://img/poster.jpg", meta.posterUrl)
        assertEquals("https://img/backdrop.jpg", meta.backdropUrl)
        assertEquals(WorkKind.MOVIE, meta.kind)
        assertEquals("nfo", meta.providerId)

        assertEquals(2, result.aliases.size)
        assertTrue(result.aliases.any { it.aliasKey == "bgm:311" && it.canonicalKey == "tmdb:movie:129" })
        assertTrue(result.aliases.any { it.aliasKey == "imdb:tt0245429" && it.canonicalKey == "tmdb:movie:129" })
    }

    @Test
    fun `NfoMetadataProvider parses episodedetails into WorkUnit`() {
        val xml = """
            <episodedetails>
                <title>冒险的终点</title>
                <season>1</season>
                <episode>1</episode>
                <aired>2023-09-29</aired>
                <plot>勇者一行归来。</plot>
                <uniqueid type="tmdb">209867</uniqueid>
            </episodedetails>
        """.trimIndent()

        val result = NfoMetadataProvider().parseNfo(xml).getOrThrow()
        assertEquals(WorkKind.TV, result.metadata.kind)
        assertEquals(1, result.units.size)
        val unit = result.units.single()
        assertEquals("S01E01", unit.unitKey)
        assertEquals(1, unit.seasonNumber)
        assertEquals(1, unit.episodeNumber)
        assertEquals("冒险的终点", unit.title)
    }

    @Test
    fun `TmdbMetadataProvider supports custom mirror baseUrl search detail and season units`() = runBlocking<Unit> {
        val seenPaths = mutableListOf<String>()
        val engine = MockEngine { req ->
            seenPaths += "${req.url.host}${req.url.encodedPath}"
            assertEquals("my-key", req.url.parameters["api_key"])
            when (req.url.encodedPath) {
                "/3/search/multi" -> respond(
                    """{"results":[{"id":550,"media_type":"movie","title":"搏击俱乐部","original_title":"Fight Club","release_date":"1999-10-15","poster_path":"/p.jpg","popularity":88.5}]}""",
                    headers = jsonHeaders,
                )
                "/3/movie/550" -> respond(
                    """{"id":550,"title":"搏击俱乐部","original_title":"Fight Club","overview":"剧情简介","release_date":"1999-10-15","poster_path":"/p.jpg","backdrop_path":"/b.jpg","imdb_id":"tt0137523","genres":[{"id":18,"name":"剧情"}],"production_companies":[{"id":1,"name":"20th Century Fox"}],"credits":{"cast":[{"name":"Brad Pitt"},{"name":"Edward Norton"}]}}""",
                    headers = jsonHeaders,
                )
                "/3/tv/209867/season/1" -> respond(
                    """{"episodes":[{"season_number":1,"episode_number":1,"name":"冒险的终点","overview":"第一集","air_date":"2023-09-29","still_path":"/s1.jpg"}]}""",
                    headers = jsonHeaders,
                )
                else -> respond("""{"status_message":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }

        val provider = TmdbMetadataProvider(
            http = HttpClient(engine),
            apiKey = "my-key",
            baseUrl = "https://tmdb-mirror.test/3",
            imageBaseUrl = "https://img-mirror.test/t/p",
            useBearerAuth = false,
            clockMillis = { 999L },
        )

        val candidates = provider.search(MetadataQuery(title = "Fight Club")).getOrThrow()
        assertEquals(1, candidates.size)
        assertEquals("tmdb:movie:550", candidates.single().canonicalKey)
        assertEquals("https://img-mirror.test/t/p/w500/p.jpg", candidates.single().posterUrl)

        val detail = assertNotNull(provider.fetchDetail("movie:550").getOrThrow())
        assertEquals("搏击俱乐部", detail.metadata.title)
        assertEquals("Fight Club", detail.metadata.originalTitle)
        assertEquals("20th Century Fox", detail.metadata.studio)
        assertEquals(listOf("Brad Pitt", "Edward Norton"), detail.metadata.actors)
        assertEquals(listOf("剧情"), detail.metadata.tags)
        assertEquals("imdb:tt0137523", detail.aliases.single().aliasKey)

        val units = provider.fetchSeasonUnits("209867", 1).getOrThrow()
        assertEquals(1, units.size)
        assertEquals("S01E01", units.single().unitKey)
        assertEquals("https://img-mirror.test/t/p/w500/s1.jpg", units.single().stillUrl)

        assertNull(provider.fetchDetail("movie:404404").getOrThrow())
        assertTrue(seenPaths.all { it.startsWith("tmdb-mirror.test/3/") })
    }

    @Test
    fun `TmdbMetadataProvider returns timeout exception instead of cancelling caller`() = runBlocking<Unit> {
        val slowEngine = MockEngine {
            delay(5_000)
            respond("{}", headers = jsonHeaders)
        }
        val provider = TmdbMetadataProvider(
            http = HttpClient(slowEngine),
            apiKey = "key",
            timeoutMillis = 80L,
        )
        val result = provider.search(MetadataQuery(title = "Inception"))
        assertIs<MetadataProviderTimeoutException>(result.exceptionOrNull())
    }

    @Test
    fun `BangumiMetadataProvider supports mirror baseUrl Bearer auth search and episodes`() = runBlocking<Unit> {
        val engine = MockEngine { req ->
            assertEquals("Bearer bgm-token", req.headers[HttpHeaders.Authorization])
            assertTrue(req.headers[HttpHeaders.UserAgent].orEmpty().contains("Piko"))
            when (req.url.encodedPath) {
                "/v0/search/subjects" -> respond(
                    """{"data":[{"id":400602,"type":2,"name":"葬送のフリーレン","name_cn":"葬送的芙莉莲","date":"2023-09-29","score":8.6,"images":{"common":"https://bgm/c.jpg","large":"https://bgm/l.jpg"}}]}""",
                    headers = jsonHeaders,
                )
                "/v0/subjects/400602" -> respond(
                    """{"id":400602,"type":2,"name":"葬送のフリーレン","name_cn":"葬送的芙莉莲","summary":"勇者打倒魔王之后的故事","date":"2023-09-29","images":{"common":"https://bgm/c.jpg","large":"https://bgm/l.jpg"},"tags":[{"name":"奇幻","count":100},{"name":"治愈","count":80}],"infobox":[{"key":"动画制作","value":"MADHOUSE"},{"key":"声优","value":[{"v":"种崎敦美"},{"v":"市之濑加那"}]}]}""",
                    headers = jsonHeaders,
                )
                "/v0/episodes" -> respond(
                    """{"data":[{"id":1,"ep":1,"sort":1,"name":"冒険の終わり","name_cn":"冒险的终点","airdate":"2023-09-29","desc":"第一话"}]}""",
                    headers = jsonHeaders,
                )
                else -> respond("""{"description":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }

        val provider = BangumiMetadataProvider(
            http = HttpClient(engine),
            baseUrl = "https://bgm-mirror.test",
            accessToken = "bgm-token",
            clockMillis = { 777L },
        )

        val candidates = provider.search(MetadataQuery(title = "芙莉莲", kind = WorkKind.ANIME)).getOrThrow()
        assertEquals(1, candidates.size)
        assertEquals("bgm:400602", candidates.single().canonicalKey)

        val detail = assertNotNull(provider.fetchDetail("400602").getOrThrow())
        assertEquals("葬送的芙莉莲", detail.metadata.title)
        assertEquals("葬送のフリーレン", detail.metadata.originalTitle)
        assertEquals("MADHOUSE", detail.metadata.studio)
        assertEquals(listOf("种崎敦美", "市之濑加那"), detail.metadata.actors)
        assertEquals(listOf("奇幻", "治愈"), detail.metadata.tags)
        assertEquals(1, detail.units.size)
        assertEquals("S01E01", detail.units.single().unitKey)
        assertEquals("冒险的终点", detail.units.single().title)
    }

    @Test
    fun `MetaTubeMetadataProvider adapts MetaTubeService workMetadata`() = runBlocking<Unit> {
        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/movies/search" -> respond(
                    """{"data":[{"id":"m1","number":"SSIS-123","title":"测试作品","provider":"FANZA"}]}""",
                    headers = jsonHeaders,
                )
                "/v1/movies/FANZA/m1" -> respond(
                    """{"data":{"id":"m1","number":"SSIS-123","title":"测试作品完整名","provider":"FANZA","cover_url":"https://img/c.jpg","big_cover_url":"https://img/big.jpg","thumb_url":"https://img/thumb.jpg","release_date":"2024-05-01","summary":"简介","actors":["演员A","演员B"],"genres":["剧情","高画质"],"maker":"S1","series":"精选系列"}}""",
                    headers = jsonHeaders,
                )
                else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }
        val prefs = MemoryPreferences().apply {
            metaTubeUrlFlow.value = "http://metatube.test"
            metaTubeTokenFlow.value = ""
        }
        val service = MetaTubeService(prefs) { HttpClient(engine) }
        val provider = MetaTubeMetadataProvider(service)

        val hits = provider.search(MetadataQuery(title = "ssis00123.mp4", kind = WorkKind.AV)).getOrThrow()
        assertEquals(1, hits.size)
        assertEquals("av:SSIS-123", hits.single().canonicalKey)

        val detail = assertNotNull(provider.fetchDetail("SSIS-123").getOrThrow())
        assertEquals("测试作品完整名", detail.metadata.title)
        assertEquals("http://metatube.test/v1/images/primary/FANZA/m1", detail.metadata.posterUrl)
        assertEquals("http://metatube.test/v1/images/backdrop/FANZA/m1", detail.metadata.backdropUrl)
        assertEquals(listOf("演员A", "演员B"), detail.metadata.actors)
        assertEquals(listOf("剧情", "高画质"), detail.metadata.tags)
        assertEquals("S1", detail.metadata.studio)
        assertEquals("精选系列", detail.metadata.series)
        assertEquals("2024-05-01", detail.metadata.releaseDate)
    }

    @Test
    fun `BangumiMetadataProvider falls back to legacy GET search when v0 POST fails or returns empty`() = runBlocking<Unit> {
        val seenRequests = mutableListOf<String>()
        val engine = MockEngine { req ->
            seenRequests += "${req.method.value} ${req.url.encodedPath}"
            when {
                req.url.encodedPath == "/v0/search/subjects" -> respond(
                    """{"title":"Bad Request","description":"invalid filter"}""",
                    HttpStatusCode.BadRequest,
                    jsonHeaders,
                )
                req.url.encodedPath.startsWith("/search/subject/") -> respond(
                    """{"results":1,"list":[{"id":311,"type":2,"name":"千と千尋の神隠し","name_cn":"千与千寻","air_date":"2001-07-20","images":false,"rating":{"score":9.3}}]}""",
                    headers = jsonHeaders,
                )
                else -> respond("""{}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }

        val provider = BangumiMetadataProvider(
            http = HttpClient(engine),
            baseUrl = "https://bgm.test",
            accessToken = "Bearer raw-token",
        )
        val hits = provider.search(MetadataQuery(title = "千与千寻", kind = WorkKind.ANIME)).getOrThrow()
        assertEquals(1, hits.size)
        assertEquals("bgm:311", hits.single().canonicalKey)
        assertEquals("千与千寻", hits.single().title)
        assertNull(hits.single().posterUrl)
        assertEquals(9.3f, hits.single().score)
        assertTrue(seenRequests.any { it.startsWith("POST /v0/search/subjects") })
        assertTrue(seenRequests.any { it.startsWith("GET /search/subject/") })
    }

    @Test
    fun `TmdbMetadataProvider normalizes bare mirror URL, strips Bearer prefix, and retries without year`() = runBlocking<Unit> {
        val seenQueries = mutableListOf<String>()
        val engine = MockEngine { req ->
            assertEquals("Bearer eyJ.payload.sig", req.headers[HttpHeaders.Authorization])
            seenQueries += "${req.url.encodedPath}?year=${req.url.parameters["year"]}"
            when {
                req.url.encodedPath == "/3/search/movie" && req.url.parameters["year"] != null -> respond(
                    """{"results":[]}""",
                    headers = jsonHeaders,
                )
                req.url.encodedPath == "/3/search/movie" -> respond(
                    """{"results":[{"id":129,"title":"千与千寻","original_title":"千と千尋の神隠し","release_date":"2001-07-20","poster_path":"/sp.jpg","popularity":77.0}]}""",
                    headers = jsonHeaders,
                )
                else -> respond("""{}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }

        val provider = TmdbMetadataProvider(
            http = HttpClient(engine),
            apiKey = "Bearer eyJ.payload.sig",
            baseUrl = "https://tmdb-bare.test",
        )
        val hits = provider.search(MetadataQuery(title = "千与千寻", year = 2002, kind = WorkKind.MOVIE)).getOrThrow()
        assertEquals(1, hits.size)
        assertEquals("tmdb:movie:129", hits.single().canonicalKey)
        assertEquals("https://image.tmdb.org/t/p/w500/sp.jpg", hits.single().posterUrl)
        assertEquals(listOf("/3/search/movie?year=2002", "/3/search/movie?year=null"), seenQueries)
    }
}
