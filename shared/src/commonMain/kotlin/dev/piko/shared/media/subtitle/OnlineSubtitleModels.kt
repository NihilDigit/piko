package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class OnlineSubtitleSource {
    XUNLEI,
    SUBTITLECAT,
    ;

    fun displayName(): String = when (this) {
        XUNLEI -> tr("迅雷字幕", "Xunlei", "Xunlei", "Xunlei", "迅雷字幕")
        SUBTITLECAT -> "SubtitleCat"
    }
}

@Serializable
enum class OnlineSubtitleLanguagePref {
    AUTO,
    SIMPLIFIED,
    TRADITIONAL,
    ;

    fun label(): String = when (this) {
        AUTO -> tr("自动（跟随界面语言）", "Auto (follow app language)", "自動（アプリ言語に追従）", "자동 (앱 언어 따름)", "自動（跟隨介面語言）")
        SIMPLIFIED -> tr("优先简体中文", "Prefer Simplified Chinese", "簡体字中国語を優先", "중국어 간체 우선", "優先簡體中文")
        TRADITIONAL -> tr("优先繁体中文", "Prefer Traditional Chinese", "繁体字中国語を優先", "중국어 번체 우선", "優先繁體中文")
    }
}

@Serializable
data class OnlineSubtitlePrefs(
    val xunleiEnabled: Boolean = true,
    val subtitleCatEnabled: Boolean = true,
    val preferredChinese: OnlineSubtitleLanguagePref = OnlineSubtitleLanguagePref.AUTO,
    val subtitleCatMaxDetails: Int = DEFAULT_SUBTITLECAT_MAX_DETAILS,
    val subtitleCatConcurrency: Int = DEFAULT_SUBTITLECAT_CONCURRENCY,
    val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
    val gracePeriodMillis: Long = DEFAULT_GRACE_PERIOD_MILLIS,
) {
    fun sanitize(): OnlineSubtitlePrefs = copy(
        subtitleCatMaxDetails = subtitleCatMaxDetails.coerceIn(MIN_SUBTITLECAT_MAX_DETAILS, MAX_SUBTITLECAT_MAX_DETAILS),
        subtitleCatConcurrency = subtitleCatConcurrency.coerceIn(MIN_SUBTITLECAT_CONCURRENCY, MAX_SUBTITLECAT_CONCURRENCY),
        requestTimeoutMillis = requestTimeoutMillis.coerceIn(MIN_REQUEST_TIMEOUT_MILLIS, MAX_REQUEST_TIMEOUT_MILLIS),
        gracePeriodMillis = gracePeriodMillis.coerceIn(MIN_GRACE_PERIOD_MILLIS, MAX_GRACE_PERIOD_MILLIS),
    )

    fun encode(): String = OnlineSubtitlePrefsJson.encodeToString(serializer(), sanitize())

    companion object {
        const val DEFAULT_SUBTITLECAT_MAX_DETAILS = 6
        const val MIN_SUBTITLECAT_MAX_DETAILS = 1
        const val MAX_SUBTITLECAT_MAX_DETAILS = 10

        const val DEFAULT_SUBTITLECAT_CONCURRENCY = 3
        const val MIN_SUBTITLECAT_CONCURRENCY = 1
        const val MAX_SUBTITLECAT_CONCURRENCY = 3

        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 12_000L
        const val MIN_REQUEST_TIMEOUT_MILLIS = 5_000L
        const val MAX_REQUEST_TIMEOUT_MILLIS = 30_000L

        const val DEFAULT_GRACE_PERIOD_MILLIS = 1_500L
        const val MIN_GRACE_PERIOD_MILLIS = 0L
        const val MAX_GRACE_PERIOD_MILLIS = 5_000L

        val DEFAULT = OnlineSubtitlePrefs()

        private val OnlineSubtitlePrefsJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun decode(serialized: String?): OnlineSubtitlePrefs {
            val raw = serialized?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT
            return runCatching {
                OnlineSubtitlePrefsJson.decodeFromString(serializer(), raw).sanitize()
            }.getOrDefault(DEFAULT)
        }
    }
}

data class OnlineSubtitleQuery(
    val rawFileName: String,
    val keyword: String,
    val extractedCode: String?,
    val gcid: String? = null,
    val cid: String? = null,
    val durationMillis: Long = 0L,
)

data class OnlineSubtitleCandidate(
    val id: String,
    val source: OnlineSubtitleSource,
    val title: String,
    val downloadUrl: String,
    val format: String,
    val languageTag: String?,
    val isMachineTranslated: Boolean = false,
    val durationMillis: Long? = null,
    val sizeBytes: Long? = null,
    val matchedByGcid: Boolean = false,
    val downloadCount: Int? = null,
    val score: Int = 0,
    val durationMatched: Boolean = false,
    val codeMatched: Boolean = false,
)

sealed interface SourceSearchStatus {
    data object Pending : SourceSearchStatus
    data class Success(val count: Int) : SourceSearchStatus
    data class Failed(val message: String) : SourceSearchStatus
    data object Disabled : SourceSearchStatus
}

data class OnlineSubtitleSearchUpdate(
    val searchSeq: Long,
    val candidates: List<OnlineSubtitleCandidate>,
    val isComplete: Boolean,
    val sourceStatuses: Map<OnlineSubtitleSource, SourceSearchStatus>,
)

class DownloadedSubtitle(
    val fileName: String,
    val utf8Bytes: ByteArray,
    val detectedLanguage: String?,
)

sealed interface OnlineSubtitleDownloadResult {
    data class Success(val subtitle: DownloadedSubtitle) : OnlineSubtitleDownloadResult
    data class RejectedBadSubtitle(val reason: String) : OnlineSubtitleDownloadResult
    data class Failed(val message: String) : OnlineSubtitleDownloadResult
}
