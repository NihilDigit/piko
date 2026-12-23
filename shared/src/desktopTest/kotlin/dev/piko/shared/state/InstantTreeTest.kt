package dev.piko.shared.state

import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PreviewTempFolder
import dev.piko.shared.naming.MediaFileInput
import dev.piko.shared.naming.NamingFixtures
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.resourceListBody
import dev.piko.shared.smoke.smoke
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 磁链面板的结构与勾选。夹具是真实种子的文件树，见 desktopTest/resources/naming/。
 */
class InstantTreeTest {

    private fun InstantTree.group(title: String): InstantGroup =
        allGroups().single { it.title == title }

    private fun InstantTree.allGroups(): List<InstantGroup> = buildList {
        fun visit(node: InstantNode) {
            if (node is InstantGroup) {
                add(node)
                node.children.forEach(::visit)
            }
        }
        roots.forEach(::visit)
    }

    /**
     * 走完整的面板状态：保守自动排除默认保留全部正常文件（含正片、字幕、PV、菜单、字体包），
     * 仅自动取消勾选高置信度广告与垃圾扩展名，并支持一键恢复。
     */
    @Test
    fun `steins gate keeps normal files selected and conservatively auto-excludes junk with 1-click restore`() = smoke { scope ->
        val files = NamingFixtures.load("steins-gate-dbd") + listOf(
            MediaFileInput("最新地址发布页.url", 256L),
            MediaFileInput("推广客户端.apk", 4096L),
        )
        val server = FakePikPakServer()
        val magnet = "magnet:?xt=urn:btih:" + "b".repeat(40)
        server.indexMagnet(magnet, resourceListBody("[DBD-Raws][命运石之门]", files.mapIndexed { i, f -> Triple(f.path, f.size, "G$i") }))
        val provider = server.provider()
        val instantRepo = InstantMagnetRepository(provider)
        val prefs = MemoryPreferences()
        val driveRepo = PikoDriveRepository(provider, prefs)
        val state = InstantSheetState(
            instantRepo, driveRepo, prefs, PreviewTempFolder(provider, driveRepo, instantRepo, scope),
            OfflinePackTracker(instantRepo, driveRepo, prefs), InstantSaveRecords(provider, null, scope), scope, magnet,
        )
        awaitUntil("解析与整理完成") { state.resolution != null }
        val tree = state.tree!!

        fun nameOf(index: Int) = state.items[index].file.path
        val selected = state.selectedIndices.map(::nameOf)
        assertTrue(selected.any { it == "[DBD-Raws][Steins;Gate][01][1080P][BDRip][HEVC-10bit][FLAC].scjp.ass" }, "正片的字幕默认保留勾选")
        assertTrue(selected.any { it.startsWith("PV/") }, "PV 属于正常附加内容，不再静默排除")
        assertTrue(selected.any { it.startsWith("Fonts/") }, "字体包属于正常内容，不再静默排除")
        assertEquals(2, state.autoExcluded.size, "仅自动排除 .url 与 .apk 高置信度垃圾")
        assertTrue(selected.none { it.endsWith(".url") || it.endsWith(".apk") })

        // 一键恢复单个被排除项与全部恢复
        val urlIndex = state.items.indexOfFirst { it.file.path.endsWith(".url") }
        val apkIndex = state.items.indexOfFirst { it.file.path.endsWith(".apk") }
        state.restoreAutoExcluded(urlIndex)
        assertTrue(urlIndex in state.sourceSelectedIndices)
        assertFalse(apkIndex in state.sourceSelectedIndices)
        state.restoreAllAutoExcluded()
        assertTrue(urlIndex in state.sourceSelectedIndices && apkIndex in state.sourceSelectedIndices)

        val episode01 = tree.rows.single { nameOf(it.index) == "[DBD-Raws][Steins;Gate][01][1080P][BDRip][HEVC-10bit][FLAC].mkv" }
        assertEquals("01", episode01.label)
        assertEquals(2, episode01.subtitleCount)
        state.setItemSelected(episode01.index, false)
        assertTrue(episode01.indices.none { it in state.selectedIndices }, "取消视频时字幕一起取消")
        state.setItemSelected(episode01.index, true)
        assertTrue(episode01.indices.all { it in state.selectedIndices }, "勾回视频时字幕一起勾回")
    }

    /**
     * 子目录里的原声 CD 与扫图不能像旧的前缀折叠那样平铺进正片：CD 归作品的「其他」分区，扫图与日志进「其他文件」，都不勾。
     */
    @Test
    fun `heike keeps cds and scans out of the episode list`() {
        val files = NamingFixtures.load("heike-vcb")
        val tree = buildInstantTree(files, "[Nekomoe kissaten&VCB-Studio] Heike Monogatari [Ma10p_1080p]")
        // 认出了作品名也不拿它命名文件夹：解析只改呈现，种子名里的发布组、画质不能丢
        assertEquals("[Nekomoe kissaten&VCB-Studio] Heike Monogatari [Ma10p_1080p]", tree.folderName)

        val work = tree.group("Heike Monogatari")
        assertEquals(listOf("Nekomoe kissaten&VCB-Studio", "1080p", "HEVC", "10bit", "FLAC"), work.tags)
        val main = work.children.filterIsInstance<InstantGroup>().single { it.title == "正片" }
        assertEquals((1..11).map { it.toString().padStart(2, '0') }, main.rows.map { it.label })
        assertTrue(main.rows.all { row -> row.indices.all { it in tree.defaultSelection } })

        val cds = work.children.filterIsInstance<InstantGroup>().single { it.title == "其他" }
        assertTrue(cds.rows.all { "/CDs/" in files[it.index].path })
        assertFalse(cds.defaultExpanded)

        val secondary = tree.group("其他文件")
        val scans = secondary.children.filterIsInstance<InstantGroup>().single { it.title == "扫图" }
        assertTrue(scans.rows.all { "/Scans/" in files[it.index].path })

        val selectedPaths = tree.defaultSelection.map { files[it].path }
        assertTrue(selectedPaths.none { "/CDs/" in it || "/Scans/" in it || "/SPs/" in it })
    }

    @Test
    fun `unrecognized files go last under other with their raw names`() {
        val files = listOf(
            MediaFileInput("[Group] Show - 01 [1080p].mkv", 700L shl 20),
            MediaFileInput("[Group] Show - 02 [1080p].mkv", 700L shl 20),
            MediaFileInput("0000-0049.mov", 300L shl 20),
        )
        val tree = buildInstantTree(files, "Show")
        val last = tree.roots.last() as InstantGroup
        assertEquals("其他", last.title)
        assertEquals(listOf("0000-0049.mov"), last.rows.map { it.label })
        assertTrue(2 in tree.defaultSelection, "认不出的视频宁可多选，不漏掉主体")
    }

    @Test
    fun `a pack of several codes lists one row per code`() {
        val files = listOf(
            MediaFileInput("ABC-123/ABC-123.mp4", 4L shl 30),
            MediaFileInput("XYZ-456/XYZ-456.mp4", 5L shl 30),
        )
        val tree = buildInstantTree(files, "精选合集")
        assertEquals(listOf("ABC-123", "XYZ-456"), tree.rows.map { it.label })
    }

    @Test
    fun `a code with a title shows the title and a code chip`() {
        val tree = buildInstantTree(listOf(MediaFileInput("ABC-123 某个片名.mp4", 4L shl 30)), "ABC-123")
        val row = tree.rows.single()
        assertEquals("某个片名", row.label)
        assertEquals("ABC-123", row.code)
    }

    /** 同一集的两种画质收成一行，低画质缩进在下面、默认不勾：PikPak 自己转码，另存一份没有用。 */
    @Test
    fun `lower quality versions sit under the largest one and stay unchecked`() {
        val files = listOf(
            MediaFileInput("[Group] Show - 01 [1080p].mkv", 1400L shl 20),
            MediaFileInput("[Group] Show - 01 [720p].mkv", 700L shl 20),
            MediaFileInput("[Group] Show - 02 [1080p].mkv", 1400L shl 20),
        )
        val tree = buildInstantTree(files, "Show")
        val episode01 = tree.rows.single { it.index == 0 }
        assertEquals(listOf(1), episode01.versions.map { it.index })
        assertEquals("720p", episode01.versions.single().label)
        assertEquals(setOf(0, 2), tree.defaultSelection)
        val flat = tree.flatten { true }
        assertEquals(flat.single { it.key == "f:0" }.depth + 1, flat.single { it.key == "f:1" }.depth)
    }
}
