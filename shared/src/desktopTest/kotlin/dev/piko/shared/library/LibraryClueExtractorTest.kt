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
}
