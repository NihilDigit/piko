package dev.piko.fork.telegram

import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import io.github.nihildigit.pikpak.FileKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramFileAccessTest {

    private val channelId = "-1001234567890"
    private val mount = LocalMount(
        mountId = "-1001234567890",
        account = "account",
        parentFolderId = "folder",
        localRootUriOrPath = TelegramMountKey.rootOf(channelId),
        fallbackName = "Telegram 频道",
        createdAtMs = 0L,
    )

    /** 目录树：频道根 → [剧集 → [E01.mkv], 说明.txt]。 */
    private class FakeGateway : TelegramGateway {
        val requested = mutableListOf<String>()

        private val tree = mapOf(
            "-1001234567890" to listOf(
                TelegramEntry("season:1", "剧集", directory = true),
                TelegramEntry("doc:1", "说明.txt", directory = false, size = 12L, mimeType = "text/plain"),
            ),
            "season:1" to listOf(
                TelegramEntry("media:1", "E01.mkv", directory = false, size = 1024L, mimeType = "video/x-matroska"),
            ),
        )

        override suspend fun children(nodeId: String): List<TelegramEntry> {
            requested += nodeId
            return tree[nodeId].orEmpty()
        }

        override fun contentUrl(mediaId: String): String = "https://gw.test/api/v1/media/$mediaId/content"
    }

    @Test
    fun `根目录映射为可再由 id 反解的本地路径`() = runBlocking {
        val gateway = FakeGateway()
        val files = TelegramFileAccess(gateway).list(mount, LocalLocation(mount.mountId))

        assertEquals(listOf("剧集", "说明.txt"), files.map { it.name })
        assertEquals(FileKind.FOLDER, files[0].kind)
        assertEquals(FileKind.FILE, files[1].kind)
        assertEquals("12", files[1].size)
        assertEquals("text/plain", files[1].mimeType)

        val season = LocalLocation.of(files[0].id) ?: error("目录 id 无法反解")
        assertEquals(listOf("剧集"), season.segments)
        assertTrue(season.directory)
        assertFalse(LocalLocation.of(files[1].id)?.directory ?: true)
    }

    @Test
    fun `进入子目录时只向网关要两侧目录并复用缓存`() = runBlocking {
        val gateway = FakeGateway()
        val access = TelegramFileAccess(gateway)
        val season = LocalLocation(mount.mountId, listOf("剧集"), directory = true)

        val first = access.list(mount, season)
        val second = access.list(mount, season)

        assertEquals(listOf("E01.mkv"), first.map { it.name })
        assertEquals(first, second)
        // 每次列目录都会请求当前节点；缓存省掉的是父级逐段解析，因此不应出现重复的频道根。
        assertEquals(listOf(channelId, "season:1", "season:1"), gateway.requested)
    }

    @Test
    fun `播放地址取自网关媒资直链`() = runBlocking {
        val gateway = FakeGateway()
        val access = TelegramFileAccess(gateway)
        val episode = LocalLocation(mount.mountId, listOf("剧集", "E01.mkv"), directory = false)

        assertEquals("https://gw.test/api/v1/media/media:1/content", access.playbackPath(mount, episode))
    }

    @Test
    fun `probe 在父目录中按名字定位文件`() = runBlocking {
        val access = TelegramFileAccess(FakeGateway())
        val episode = LocalLocation(mount.mountId, listOf("剧集", "E01.mkv"), directory = false)

        assertEquals("E01.mkv", access.probe(mount, episode)?.name)
        assertNull(access.probe(mount, episode.copy(segments = listOf("剧集", "缺失.mkv"))))
    }

    @Test
    fun `挂载根只接受 Telegram 频道地址`() {
        assertEquals("tg://telegram/-1001234567890", TelegramMountKey.rootOf(channelId))
        assertTrue(TelegramMountKey.isTelegram(TelegramMountKey.rootOf(channelId)))
        assertEquals(channelId, TelegramMountKey.channelIdOf(TelegramMountKey.rootOf(channelId)))
        assertFalse(TelegramMountKey.isTelegram("content://com.android.externalstorage.documents/tree/primary"))
        assertNull(TelegramMountKey.channelIdOf("content://tree/primary"))
    }

    @Test
    fun `网关直链被识别为可交给播放器的远端地址`() {
        assertTrue(TelegramStreamUrl.isStreamUrl("https://gw.test/api/v1/media/media:1/content?token=t"))
        assertTrue(TelegramStreamUrl.isStreamUrl("http://127.0.0.1:8080/x"))
        assertFalse(TelegramStreamUrl.isStreamUrl("/sdcard/Movies/a.mkv"))
        assertFalse(TelegramStreamUrl.isStreamUrl("content://com.android.externalstorage.documents/tree/primary"))
        assertFalse(TelegramStreamUrl.isStreamUrl(null))
    }

    @Test
    fun `文件名里的冒号与斜杠能转义后再解回`() = runBlocking {
        val entry = TelegramEntry("media:9", "S01:E01/花絮.mkv", directory = false, size = 1L, mimeType = "video/x-matroska")
        val gateway = object : TelegramGateway {
            override suspend fun children(nodeId: String): List<TelegramEntry> =
                if (nodeId == channelId) listOf(entry) else emptyList()

            override fun contentUrl(mediaId: String): String = "https://gw.test/$mediaId"
        }
        val file = TelegramFileAccess(gateway).list(mount, LocalLocation(mount.mountId)).single()

        assertEquals("S01:E01/花絮.mkv", file.name)
        val decoded = LocalLocation.of(file.id) ?: error("Telegram 文件 id 无法反解")
        // id 里存的是转义段（LocalLocation 禁止冒号和斜杠），还原后仍是原文件名。
        assertEquals(listOf("S01%3AE01%2F花絮.mkv"), decoded.segments)
        assertEquals("S01:E01/花絮.mkv", TelegramPath.decode(decoded.segments.single()))
        assertEquals("https://gw.test/media:9", TelegramFileAccess(gateway).playbackPath(mount, decoded))
    }
}
