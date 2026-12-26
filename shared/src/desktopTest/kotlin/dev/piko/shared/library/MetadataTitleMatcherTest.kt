package dev.piko.shared.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataTitleMatcherTest {

    @Test
    fun diacriticAndTokenCoverageMatchesSteinsGateDejaVuMovieOver23Beta() {
        val movieCandidate = MetadataCandidate(
            canonicalKey = "tmdb:movie:225745",
            providerId = TmdbMetadataProvider.PROVIDER_ID,
            externalId = "movie:225745",
            title = "Steins;Gate: The Movie - Load Region of Déjà Vu",
            originalTitle = "劇場版 STEINS;GATE 負荷領域のデジャヴ",
            releaseDate = "2013-04-20",
            kind = WorkKind.MOVIE,
            score = 25f,
        )
        val special23Beta = MetadataCandidate(
            canonicalKey = "tmdb:movie:372191",
            providerId = TmdbMetadataProvider.PROVIDER_ID,
            externalId = "movie:372191",
            title = "命运石之门23β：境界面上的缺失之环",
            originalTitle = "STEINS;GATE #23(β) 境界面上のミッシングリンク",
            releaseDate = "2015-12-03",
            kind = WorkKind.MOVIE,
            score = 30f,
        )

        val simMovie = MetadataTitleMatcher.titleSimilarity("Steins;Gate Deja vu", movieCandidate.title)
        val sim23Beta = MetadataTitleMatcher.titleSimilarity("Steins;Gate Deja vu", special23Beta.originalTitle!!)
        assertTrue(simMovie >= MetadataTitleMatcher.MIN_LEVENSHTEIN_SIMILARITY, "Expected movie match >= 0.80, got $simMovie")
        assertTrue(sim23Beta < MetadataTitleMatcher.MIN_LEVENSHTEIN_SIMILARITY, "Expected 23β rejected, got $sim23Beta")

        val picked = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Steins;Gate Deja vu", kind = WorkKind.MOVIE),
            candidates = listOf(special23Beta, movieCandidate),
        )
        assertNotNull(picked)
        assertEquals("tmdb:movie:225745", picked.canonicalKey)
    }

    @Test
    fun bareFranchiseTitleDoesNotFalselyAccept23BetaSpecial() {
        val special23Beta = MetadataCandidate(
            canonicalKey = "tmdb:movie:372191",
            providerId = TmdbMetadataProvider.PROVIDER_ID,
            externalId = "movie:372191",
            title = "命运石之门23β：境界面上的缺失之环",
            originalTitle = "STEINS;GATE #23(β) 境界面上のミッシングリンク",
            releaseDate = "2015-12-03",
            kind = WorkKind.MOVIE,
            score = 30f,
        )

        val picked = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "命运石之门", kind = null),
            candidates = listOf(special23Beta),
        )
        assertNull(picked, "Bare franchise title must not auto-match a 23β special")
    }

    @Test
    fun explicitMovieQueryRejectsTvSeriesCandidate() {
        val tvSeries = MetadataCandidate(
            canonicalKey = "bgm:207195",
            providerId = BangumiMetadataProvider.PROVIDER_ID,
            externalId = "207195",
            title = "摇曳露营△",
            originalTitle = "ゆるキャン△",
            aliases = listOf("Yuru Camp"),
            releaseDate = "2018-01-04",
            kind = WorkKind.ANIME,
            isMovieOrTheatrical = false,
            score = 95f,
        )
        val movie = MetadataCandidate(
            canonicalKey = "bgm:262898",
            providerId = BangumiMetadataProvider.PROVIDER_ID,
            externalId = "262898",
            title = "摇曳露营△ 剧场版",
            originalTitle = "映画 ゆるキャン△",
            aliases = listOf("Yuru Camp Movie"),
            releaseDate = "2022-07-01",
            kind = WorkKind.MOVIE,
            isMovieOrTheatrical = true,
            score = 80f,
        )

        val picked = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Yuru Camp Movie", kind = null),
            candidates = listOf(tvSeries, movie),
        )
        assertNotNull(picked)
        assertEquals("bgm:262898", picked.canonicalKey)
    }
}
