package dev.piko.ui.screens.settings

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetadataSourcesSettingsTest {
    private val forbiddenDots = listOf('·', '•', '・', '∙', '‧')

    @Test
    fun baseUrlValidationAcceptsBlankAndHttpSchemesOnly() {
        assertTrue(isValidMetadataBaseUrl(""))
        assertTrue(isValidMetadataBaseUrl("   "))
        assertTrue(isValidMetadataBaseUrl("https://api.themoviedb.org/3"))
        assertTrue(isValidMetadataBaseUrl("http://192.168.1.2:8080"))
        assertFalse(isValidMetadataBaseUrl("ftp://example.com"))
        assertFalse(isValidMetadataBaseUrl("api.themoviedb.org"))
    }

    @Test
    fun summariesContainNoMiddleDots() {
        val configs = listOf(
            MetadataSourcesUiConfig(),
            MetadataSourcesUiConfig(tmdbApiKey = "secret"),
            MetadataSourcesUiConfig(tmdbApiKey = "secret", tmdbBaseUrl = "https://mirror.example.com/tmdb"),
            MetadataSourcesUiConfig(bangumiToken = "token"),
            MetadataSourcesUiConfig(bangumiBaseUrl = "https://mirror.example.com/bgm"),
            MetadataSourcesUiConfig(bangumiToken = "token", bangumiBaseUrl = "https://mirror.example.com/bgm"),
        )
        configs.forEach { config ->
            val texts = listOf(tmdbSummary(config), bangumiSummary(config))
            texts.forEach { text ->
                forbiddenDots.forEach { dot ->
                    assertFalse(text.contains(dot), "Summary must not contain '$dot': $text")
                }
            }
        }
    }

    @Test
    fun metadataSourceSearchMatchesAllProviders() {
        assertTrue(matchesMetadataSourceQuery("TMDB"))
        assertTrue(matchesMetadataSourceQuery("bangumi"))
        assertTrue(matchesMetadataSourceQuery(".nfo"))
        assertTrue(matchesMetadataSourceQuery("元数据"))
        assertTrue(matchesMetadataSourceQuery("MetaTube"))
        assertFalse(matchesMetadataSourceQuery("WebDAV"))
    }

    @Test
    fun connectionTestFailureFormattingContainsDetailAndNoMiddleDots() {
        val withMessage = formatConnectionTestFailure(IllegalStateException("HTTP 401 Unauthorized"))
        assertTrue(withMessage.contains("HTTP 401 Unauthorized"))
        val withoutMessage = formatConnectionTestFailure(IllegalStateException())
        assertTrue(withoutMessage.contains("IllegalStateException"))

        listOf(withMessage, withoutMessage).forEach { text ->
            forbiddenDots.forEach { dot ->
                assertFalse(text.contains(dot), "Failure message must not contain '$dot': $text")
            }
        }
    }

    @Test
    fun tmdbSetupGuideAndAttributionAreCompleteAndContainNoMiddleDots() {
        val guide = tmdbSetupGuide()
        assertTrue(guide.contains("themoviedb.org"))
        assertTrue(guide.contains("Developer"))
        assertTrue(guide.contains("Commercial"))

        val attribution = tmdbAttributionText()
        assertTrue(attribution.contains("TMDB API"))
        assertTrue(attribution.contains("TMDB"))

        listOf(guide, attribution).forEach { text ->
            forbiddenDots.forEach { dot ->
                assertFalse(text.contains(dot), "TMDB dialog copy must not contain '$dot': $text")
            }
        }
    }
}
