package dev.piko.shared.library

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
