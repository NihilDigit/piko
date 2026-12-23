package dev.piko.shared.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryClueExtractorTest {

    @Test
    fun `extracts AV code, split partIndex, and version attrs`() {
        val cd1 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "f1",
                parentId = "dir1",
                name = "SSIS-123-CD1-4K-C.mp4",
                isVideo = true,
            ),
        )
        assertEquals("SSIS-123", cd1.avCode)
        assertEquals(WorkKind.AV, cd1.kindHint)
        assertEquals(1, cd1.partIndex)
        assertEquals(BindingRole.MAIN, cd1.role)
        assertTrue("4K" in cd1.versionAttrs)
        assertTrue("中字" in cd1.versionAttrs)

        val cd2 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "f2",
                parentId = "dir1",
                name = "SSIS-123-CD2-无码.mp4",
                isVideo = true,
            ),
        )
        assertEquals("SSIS-123", cd2.avCode)
        assertEquals(2, cd2.partIndex)
        assertTrue("无码" in cd2.versionAttrs)
        assertEquals(cd1.scrapeGroupKey, cd2.scrapeGroupKey)
    }

    @Test
    fun `extracts movie clean title, year, and 4K HDR Remux attrs`() {
        val clue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "m1",
                parentId = "movies",
                name = "Dune.Part.Two.2024.2160p.HDR10.Remux.mkv",
                isVideo = true,
            ),
        )
        assertNull(clue.avCode)
        assertEquals(WorkKind.MOVIE, clue.kindHint)
        assertEquals(2024, clue.year)
        assertNotNull(clue.title)
        assertTrue(clue.title!!.contains("Dune", ignoreCase = true))
        assertTrue("4K" in clue.versionAttrs)
        assertTrue("HDR" in clue.versionAttrs)
        assertTrue("Remux" in clue.versionAttrs)
    }

    @Test
    fun `extracts TV season and episode with parent folder title fallback`() {
        val clue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "tv1",
                parentId = "s2",
                name = "S02E05.1080p.WEB-DL.mkv",
                isVideo = true,
            ),
            parentFolderName = "Breaking Bad (2008)",
        )
        assertEquals(WorkKind.TV, clue.kindHint)
        assertEquals(2, clue.seasonNumber)
        assertEquals(5, clue.episodeNumber)
        assertEquals("S02E05", clue.unitKey)
        assertEquals(2008, clue.year)
        assertEquals("Breaking Bad", clue.title)
        assertTrue("1080p" in clue.versionAttrs)
    }

    @Test
    fun `extracts anime clue from fansub naming`() {
        val clue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "a1",
                parentId = "anime",
                name = "[VCB-Studio] Sousou no Frieren [05][Ma10p_1080p][BDRip].mkv",
                isVideo = true,
            ),
        )
        assertEquals(WorkKind.ANIME, clue.kindHint)
        assertEquals(5, clue.episodeNumber)
        assertEquals("E05", clue.unitKey)
        assertTrue("1080p" in clue.versionAttrs)
        assertNotNull(clue.title)
    }

    @Test
    fun `detects sample and subtitle roles`() {
        val sample = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "s1", parentId = "d1", name = "Dune.2021.sample.mkv", isVideo = true),
        )
        assertEquals(BindingRole.SAMPLE, sample.role)

        val sub = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "s2", parentId = "d1", name = "Dune.2021.chs.ass", isVideo = false),
        )
        assertEquals(BindingRole.SUBTITLE, sub.role)
    }

    @Test
    fun `extracts clean primary CJK title from bilingual anime fansub release`() {
        val ep1 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "a1",
                parentId = "anime",
                name = "[ANi] 葬送的芙莉莲 / Sousou no Frieren - 01 [1080P][Baha][WEB-DL][AAC AVC][CHT].mp4",
                isVideo = true,
            ),
        )
        val ep2 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "a2",
                parentId = "anime",
                name = "[ANi] 葬送的芙莉莲 / Sousou no Frieren - 02 [1080P][Baha][WEB-DL][AAC AVC][CHT].mp4",
                isVideo = true,
            ),
        )
        assertEquals(WorkKind.ANIME, ep1.kindHint)
        assertEquals("葬送的芙莉莲", ep1.title)
        assertEquals(1, ep1.episodeNumber)
        assertEquals(2, ep2.episodeNumber)
        assertNotNull(ep1.scrapeGroupKey)
        assertEquals(ep1.scrapeGroupKey, ep2.scrapeGroupKey)
    }

    @Test
    fun `falls back to grandparent folder when parent folder is Season 1`() {
        val clue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "e3",
                parentId = "s1",
                name = "S01E03.1080p.mkv",
                isVideo = true,
            ),
            parentFolderName = "Season 1",
            grandParentFolderName = "进击的巨人 (2013)",
        )
        assertEquals(WorkKind.TV, clue.kindHint)
        assertEquals("进击的巨人", clue.title)
        assertEquals(2013, clue.year)
        assertEquals(1, clue.seasonNumber)
        assertEquals(3, clue.episodeNumber)
        assertEquals("S01E03", clue.unitKey)
    }

    @Test
    fun `rejects pure CJK episode filename as title and falls back to parent folder`() {
        val clue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "e1",
                parentId = "show",
                name = "第01集.mkv",
                isVideo = true,
            ),
            parentFolderName = "漫长的季节 (2023)",
        )
        assertEquals("漫长的季节", clue.title)
        assertEquals(2023, clue.year)
        assertEquals(1, clue.episodeNumber)
        assertNotNull(clue.scrapeGroupKey)
    }

    @Test
    fun `golden regression - The Fifth Republic E01 MBC SDTVRip XviD`() {
        val clue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "fr1",
                parentId = "drama",
                name = "The Fifth Republic E01 MBC SDTVRip XviD.avi",
                isVideo = true,
            ),
        )
        assertEquals("The Fifth Republic", clue.title)
        assertEquals(1, clue.episodeNumber)
        assertEquals("E01", clue.unitKey)
        assertEquals(BindingRole.MAIN, clue.role)
    }

    @Test
    fun `golden regression - all-bracketed CJK fansub Legal High main episode and extra clip share work group`() {
        val extraClip = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "lh_clip",
                parentId = "drama",
                name = "[DBD-Raws][胜者即是正义][片段][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                isVideo = true,
            ),
        )
        val mainEp2 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "lh_ep2",
                parentId = "drama",
                name = "[DBD-Raws][胜者即是正义][02][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                isVideo = true,
            ),
        )

        assertEquals("胜者即是正义", mainEp2.title)
        assertEquals(BindingRole.MAIN, mainEp2.role)
        assertEquals(2, mainEp2.episodeNumber)
        assertEquals("E02", mainEp2.unitKey)

        assertEquals("胜者即是正义", extraClip.title)
        assertEquals(BindingRole.EXTRA, extraClip.role)
        assertNull(extraClip.episodeNumber)
        assertNull(extraClip.unitKey)

        assertNotNull(mainEp2.scrapeGroupKey)
        assertEquals(mainEp2.scrapeGroupKey, extraClip.scrapeGroupKey)
    }

    @Test
    fun `golden regression - Yuru Camp Season 2 IV01 and CM are EXTRA with no Season 2 leak into E02`() {
        val iv01 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "yc_iv",
                parentId = "anime",
                name = "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [IV01][Ma10p_1080p][x265_aac].mkv",
                isVideo = true,
            ),
        )
        val cm = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "yc_cm",
                parentId = "anime",
                name = "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [CM][Ma10p_1080p][x265_flac].mkv",
                isVideo = true,
            ),
        )
        val ep01 = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "yc_ep1",
                parentId = "anime",
                name = "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [01][Ma10p_1080p][x265_flac].mkv",
                isVideo = true,
            ),
        )

        assertEquals("Yuru Camp", iv01.title)
        assertEquals(2, iv01.seasonNumber)
        assertEquals(BindingRole.EXTRA, iv01.role)
        assertNull(iv01.episodeNumber)
        assertNull(iv01.unitKey)

        assertEquals("Yuru Camp", cm.title)
        assertEquals(2, cm.seasonNumber)
        assertEquals(BindingRole.EXTRA, cm.role)
        assertNull(cm.episodeNumber)
        assertNull(cm.unitKey)

        assertEquals("Yuru Camp", ep01.title)
        assertEquals(2, ep01.seasonNumber)
        assertEquals(1, ep01.episodeNumber)
        assertEquals("S02E01", ep01.unitKey)
        assertEquals(BindingRole.MAIN, ep01.role)

        assertNotNull(ep01.scrapeGroupKey)
        assertEquals(ep01.scrapeGroupKey, iv01.scrapeGroupKey)
        assertEquals(ep01.scrapeGroupKey, cm.scrapeGroupKey)
    }

    @Test
    fun `golden regression - Steins Gate main episode and Cognitive Computing spin-off never collide and no false Chinese subtitle badge`() {
        val packFolder = "[DBD-Raws][命运石之门][01-24TV全集+SP+剧场版+特典映像][1080P][BDRip][HEVC-10bit][简繁日双语外挂][FLAC][MKV]"

        val mainEp01 = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "sg_ep01",
                parentId = "sg_dir",
                name = "[DBD-Raws][Steins;Gate][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                isVideo = true,
            ),
            parentFolderName = packFolder,
        )
        val spinoffEp01 = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "sg_cc_01",
                parentId = "sg_dir",
                name = "[DBD-Raws][Steins;Gate][Soumei Eichi no Cognitive Computing][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                isVideo = true,
            ),
            parentFolderName = packFolder,
        )
        val ep23Beta = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "sg_ep23_beta",
                parentId = "sg_dir",
                name = "[DBD-Raws][Steins;Gate][23][Beta.Ver][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                isVideo = true,
            ),
            parentFolderName = packFolder,
        )

        assertEquals("Steins;Gate", mainEp01.title)
        assertEquals(BindingRole.MAIN, mainEp01.role)
        assertEquals(1, mainEp01.episodeNumber)
        assertEquals("E01", mainEp01.unitKey)
        assertFalse("中字" in mainEp01.versionAttrs, "Parent folder subtitle tag must not leak into raw MKV")

        assertEquals("Steins;Gate Soumei Eichi no Cognitive Computing", spinoffEp01.title)
        assertTrue(
            "Soumei Eichi no Cognitive Computing" in spinoffEp01.alternateTitles,
            "Compound bracketed spin-off should include distinct secondary subtitle in alternateTitles",
        )
        assertNotEquals(mainEp01.scrapeGroupKey, spinoffEp01.scrapeGroupKey)
        assertFalse(
            spinoffEp01.alternateTitles.any { it == "命运石之门" },
            "Spin-off must not inherit parent pack folder title as alternate fallback",
        )
        assertFalse("中字" in spinoffEp01.versionAttrs, "'Eichi' and parent folder must not trigger false 中字")
        assertEquals(5, LibraryClueExtractor.EXTRACTOR_VERSION)

        // Post-episode version tag [Beta.Ver] stays in main Steins;Gate work on E23.
        assertEquals("Steins;Gate", ep23Beta.title)
        assertEquals(mainEp01.scrapeGroupKey, ep23Beta.scrapeGroupKey)
        assertEquals(23, ep23Beta.episodeNumber)
        assertEquals("E23", ep23Beta.unitKey)
        assertFalse("中字" in ep23Beta.versionAttrs)

        // Explicit subtitle markers in the filename itself still attach 中字.
        val withExplicitSub = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "sub_ep",
                parentId = "anime",
                name = "[smzase&Y-Raws] Saijo no Osewa - S01E08 - [CHI_JPN][WebRip H265 10bit 1080P].mkv",
                isVideo = true,
            ),
        )
        assertTrue("中字" in withExplicitSub.versionAttrs)

        // Files inside an OVA/Specials folder are classified as EXTRA and never claim main E01.
        val ovaInFolder = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "ova_01",
                parentId = "ova_dir",
                name = "[DBD-Raws][Steins;Gate][01][1080P][BDRip].mkv",
                isVideo = true,
            ),
            parentFolderName = "OVA",
            grandParentFolderName = packFolder,
        )
        assertEquals(BindingRole.EXTRA, ovaInFolder.role)
        assertNull(ovaInFolder.unitKey)
    }

    @Test
    fun `golden regression - Roger Waters The Wall 2014 BluRay movie extraction`() {
        val clue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "rw_wall",
                parentId = "rw_dir",
                name = "Roger.Waters-The.Wall.2014.Bluray.1080p.TrueHD-7.1.Atm.x264-Grym.mkv",
                isVideo = true,
            ),
            parentFolderName = "Roger.Waters-The.Wall.2014.Bluray.1080p.TrueHD-7.1.Atm.x264-Grym",
        )
        assertEquals("Roger Waters The Wall", clue.title)
        assertEquals(2014, clue.year)
        assertEquals(WorkKind.MOVIE, clue.kindHint)
        assertEquals(BindingRole.MAIN, clue.role)
        assertNull(clue.episodeNumber)
        assertFalse("中字" in clue.versionAttrs)
    }

    @Test
    fun `extracts FC2-PPV codes from direct filenames, variants, and parent folder names`() {
        val direct = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "fc1", parentId = "d", name = "FC2-PPV-1234567.mp4", isVideo = true),
        )
        assertEquals("FC2-PPV-1234567", direct.avCode)
        assertEquals(WorkKind.AV, direct.kindHint)

        val variant = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "fc2", parentId = "d", name = "fc2ppv-2345678.mp4", isVideo = true),
        )
        assertEquals("FC2-PPV-2345678", variant.avCode)
        assertEquals(WorkKind.AV, variant.kindHint)

        val spaced = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "fc3", parentId = "d", name = "FC2 3456789.mp4", isVideo = true),
        )
        assertEquals("FC2-PPV-3456789", spaced.avCode)
        assertEquals(WorkKind.AV, spaced.kindHint)

        val fromParentFolder = LibraryClueExtractor.extract(
            file = LibraryFileInput(fileId = "fc4", parentId = "fdir", name = "1.mp4", isVideo = true),
            parentFolderName = "FC2-PPV-4567890",
        )
        assertEquals("FC2-PPV-4567890", fromParentFolder.avCode)
        assertEquals(WorkKind.AV, fromParentFolder.kindHint)

        val prefixed = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "fc5", parentId = "d", name = "【中字】FC2-PPV-5678901.mp4", isVideo = true),
        )
        assertEquals("FC2-PPV-5678901", prefixed.avCode)
        assertEquals(WorkKind.AV, prefixed.kindHint)
    }

    @Test
    fun `extracts real Sukebei FC2 and JAV filename patterns cleanly`() {
        val fc2Titled = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "sk1",
                parentId = "d",
                name = "FC2-PPV-1933860 【SP版】制服ギャルをバーチェアに乗せてバックでオナホ扱い.mp4",
                isVideo = true,
            ),
        )
        assertEquals("FC2-PPV-1933860", fc2Titled.avCode)
        assertEquals(WorkKind.AV, fc2Titled.kindHint)

        val fc2Part1 = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk2", parentId = "d", name = "FC2PPV-4380700-1.mp4", isVideo = true),
        )
        val fc2Part2 = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk3", parentId = "d", name = "FC2PPV-4380700-2.mp4", isVideo = true),
        )
        assertEquals("FC2-PPV-4380700", fc2Part1.avCode)
        assertEquals("FC2-PPV-4380700", fc2Part2.avCode)
        assertEquals(1, fc2Part1.partIndex)
        assertEquals(2, fc2Part2.partIndex)
        assertEquals(fc2Part1.scrapeGroupKey, fc2Part2.scrapeGroupKey)

        val fc2ParentFolder = LibraryClueExtractor.extract(
            file = LibraryFileInput(fileId = "sk4", parentId = "f", name = "video.mp4", isVideo = true),
            parentFolderName = "FC2-1174741 [高画质] 标题",
        )
        assertEquals("FC2-PPV-1174741", fc2ParentFolder.avCode)

        val avop = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk5", parentId = "d", name = "AVOP-069-U 100人×中出し 上原亜衣.mkv", isVideo = true),
        )
        assertEquals("AVOP-069", avop.avCode)
        assertEquals(WorkKind.AV, avop.kindHint)

        val ipzz = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk6", parentId = "d", name = "IPZZ-545-U 桃乃木かな大乱交レ×プ 20FUCK 20発オーバー！！.mp4", isVideo = true),
        )
        assertEquals("IPZZ-545", ipzz.avCode)

        val sitePrefixed = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk7", parentId = "d", name = "[88k.me]ap-678-2.mp4", isVideo = true),
        )
        assertEquals("AP-678", sitePrefixed.avCode)
        assertEquals(2, sitePrefixed.partIndex)

        val restoredLtx = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "sk8",
                parentId = "d",
                name = "GVH-202_restoredltx.mp4 LTX",
                mimeType = "video/mp4",
                isVideo = true,
            ),
        )
        assertEquals("GVH-202", restoredLtx.avCode)

        val domainPrefixedLtx = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "sk9",
                parentId = "d",
                name = "avfan10.com@MEYD-780_restored_wm.mp4 LTX",
                mimeType = "video/mp4",
                isVideo = true,
            ),
        )
        assertEquals("MEYD-780", domainPrefixedLtx.avCode)

        val amateur = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "sk10", parentId = "d", name = "HOMEV-061 かな(姉).mp4", isVideo = true),
        )
        assertEquals("HOMEV-061", amateur.avCode)
    }
}
