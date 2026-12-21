package dev.piko.shared.media.subtitle

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class OnlineSubtitleService(
    private val preferences: PikoUserPreferences? = null,
    private val providers: List<OnlineSubtitleProvider>? = null,
    private val newHttpClient: () -> HttpClient,
) : AutoCloseable {
    @kotlin.concurrent.Volatile
    private var createdHttp: HttpClient? = null

    private val http: HttpClient by lazy {
        val base = newHttpClient().also { createdHttp = it }
        base.config { followRedirects = false }
    }

    private val providerList: List<OnlineSubtitleProvider> by lazy {
        providers ?: listOf(
            XunleiSubtitleProvider(http),
            SubtitleCatProvider(http),
        )
    }

    override fun close() {
        val client = createdHttp
        createdHttp = null
        client?.close()
    }

    private val cacheLock = Mutex()
    private val byteCache = LinkedHashMap<String, CachedSubtitleEntry>(MAX_CACHE_ENTRIES, 0.75f)
    private var totalCachedBytes = 0

    suspend fun currentPrefs(): OnlineSubtitlePrefs =
        (preferences?.onlineSubtitlePrefsFlow?.first() ?: preferences?.currentSnapshot?.onlineSubtitlePrefs ?: OnlineSubtitlePrefs.DEFAULT)
            .sanitize()

    fun search(
        query: OnlineSubtitleQuery,
        searchSeq: Long,
        prefsOverride: OnlineSubtitlePrefs? = null,
    ): Flow<OnlineSubtitleSearchUpdate> = channelFlow {
        val config = (prefsOverride ?: currentPrefs()).sanitize()
        val activeProviders = providerList.filter { provider ->
            when (provider.source) {
                OnlineSubtitleSource.XUNLEI -> config.xunleiEnabled
                OnlineSubtitleSource.SUBTITLECAT -> config.subtitleCatEnabled
            }
        }
        val statuses = LinkedHashMap<OnlineSubtitleSource, SourceSearchStatus>().apply {
            for (src in OnlineSubtitleSource.entries) {
                put(src, if (activeProviders.any { it.source == src }) SourceSearchStatus.Pending else SourceSearchStatus.Disabled)
            }
        }

        if (activeProviders.isEmpty() || (query.keyword.isBlank() && query.gcid.isNullOrBlank())) {
            send(
                OnlineSubtitleSearchUpdate(
                    searchSeq = searchSeq,
                    candidates = emptyList(),
                    isComplete = true,
                    sourceStatuses = statuses.toMap(),
                ),
            )
            return@channelFlow
        }

        send(
            OnlineSubtitleSearchUpdate(
                searchSeq = searchSeq,
                candidates = emptyList(),
                isComplete = false,
                sourceStatuses = statuses.toMap(),
            ),
        )

        val collected = ArrayList<OnlineSubtitleCandidate>()
        val sourceWaiters = activeProviders.associate { provider ->
            provider.source to async {
                val res = withTimeoutOrNull(config.requestTimeoutMillis + SOURCE_TIMEOUT_SLACK_MS) {
                    provider.search(query, config)
                } ?: Result.failure(IllegalStateException("Timed out"))
                provider.source to res
            }
        }

        val remaining = sourceWaiters.toMutableMap()
        val graceSignal = CompletableDeferred<Unit>()
        var graceStarted = false
        var graceFired = false

        val overallDeadlineJob = launch {
            delay(config.requestTimeoutMillis + OVERALL_TIMEOUT_SLACK_MS)
        }

        try {
            while (remaining.isNotEmpty() && overallDeadlineJob.isActive) {
                val event = select<SearchLoopEvent> {
                    for ((src, deferred) in remaining) {
                        deferred.onAwait { (_, result) -> SearchLoopEvent.SourceDone(src, result) }
                    }
                    if (graceStarted && !graceFired) {
                        graceSignal.onAwait { SearchLoopEvent.GraceExpired }
                    }
                    overallDeadlineJob.onJoin { SearchLoopEvent.OverallTimeout }
                }

                when (event) {
                    is SearchLoopEvent.SourceDone -> {
                        remaining.remove(event.source)
                        event.result.fold(
                            onSuccess = { list ->
                                statuses[event.source] = SourceSearchStatus.Success(list.size)
                                collected += list
                                PikoLog.d(TAG, "Provider ${event.source.name} returned ${list.size} candidate(s) for seq=$searchSeq")
                            },
                            onFailure = { error ->
                                val msg = error.message ?: "Request failed"
                                statuses[event.source] = SourceSearchStatus.Failed(msg)
                                PikoLog.w(TAG, "Provider ${event.source.name} failed for seq=$searchSeq: ${error::class.simpleName}: $msg")
                            },
                        )

                        if (remaining.isEmpty()) {
                            val ranked = OnlineSubtitleRanker.rankAndDeduplicate(collected, query, config)
                            send(
                                OnlineSubtitleSearchUpdate(
                                    searchSeq = searchSeq,
                                    candidates = ranked,
                                    isComplete = true,
                                    sourceStatuses = statuses.toMap(),
                                ),
                            )
                            return@channelFlow
                        }

                        if (!graceStarted) {
                            graceStarted = true
                            if (config.gracePeriodMillis <= 0L) {
                                graceFired = true
                                val ranked = OnlineSubtitleRanker.rankAndDeduplicate(collected, query, config)
                                send(
                                    OnlineSubtitleSearchUpdate(
                                        searchSeq = searchSeq,
                                        candidates = ranked,
                                        isComplete = false,
                                        sourceStatuses = statuses.toMap(),
                                    ),
                                )
                            } else {
                                launch {
                                    delay(config.gracePeriodMillis)
                                    graceSignal.complete(Unit)
                                }
                            }
                        } else if (graceFired) {
                            val ranked = OnlineSubtitleRanker.rankAndDeduplicate(collected, query, config)
                            send(
                                OnlineSubtitleSearchUpdate(
                                    searchSeq = searchSeq,
                                    candidates = ranked,
                                    isComplete = false,
                                    sourceStatuses = statuses.toMap(),
                                ),
                            )
                        }
                    }

                    SearchLoopEvent.GraceExpired -> {
                        graceFired = true
                        val ranked = OnlineSubtitleRanker.rankAndDeduplicate(collected, query, config)
                        send(
                            OnlineSubtitleSearchUpdate(
                                searchSeq = searchSeq,
                                candidates = ranked,
                                isComplete = false,
                                sourceStatuses = statuses.toMap(),
                            ),
                        )
                    }

                    SearchLoopEvent.OverallTimeout -> {
                        for ((src, deferred) in remaining) {
                            deferred.cancel()
                            statuses[src] = SourceSearchStatus.Failed("Timed out")
                        }
                        remaining.clear()
                    }
                }
            }

            val finalRanked = OnlineSubtitleRanker.rankAndDeduplicate(collected, query, config)
            send(
                OnlineSubtitleSearchUpdate(
                    searchSeq = searchSeq,
                    candidates = finalRanked,
                    isComplete = true,
                    sourceStatuses = statuses.toMap(),
                ),
            )
        } finally {
            overallDeadlineJob.cancel()
            for (deferred in sourceWaiters.values) {
                if (deferred.isActive) deferred.cancel()
            }
        }
    }

    suspend fun downloadAndValidate(
        candidate: OnlineSubtitleCandidate,
        prefsOverride: OnlineSubtitlePrefs? = null,
    ): OnlineSubtitleDownloadResult {
        val cacheKey = "${candidate.source.name}|${candidate.downloadUrl.trim()}"
        val cached = cacheLock.withLock {
            byteCache.remove(cacheKey)?.also { entry ->
                byteCache[cacheKey] = entry
            }
        }
        if (cached != null) {
            return OnlineSubtitleDownloadResult.Success(
                DownloadedSubtitle(
                    fileName = candidate.title,
                    utf8Bytes = cached.utf8Bytes,
                    detectedLanguage = cached.detectedLanguage,
                ),
            )
        }

        val config = (prefsOverride ?: currentPrefs()).sanitize()
        val provider = providerList.firstOrNull { it.source == candidate.source }
            ?: return OnlineSubtitleDownloadResult.Failed(
                tr("未找到对应的字幕源", "Subtitle provider not found", "字幕プロバイダーが見つかりません", "자막 제공자를 찾을 수 없습니다", "找不到對應的字幕來源"),
            )

        val rawResult = provider.download(candidate, config)
        val rawBytes = rawResult.getOrElse { error ->
            PikoLog.w(TAG, "Download failed from ${candidate.source.name}: ${error::class.simpleName}: ${error.message}")
            return OnlineSubtitleDownloadResult.Failed(
                error.message ?: tr("下载字幕失败", "Failed to download subtitle", "字幕のダウンロードに失敗しました", "자막 다운로드 실패", "下載字幕失敗"),
            )
        }

        val validated = OnlineSubtitleValidator.validateAndNormalize(rawBytes, candidate.title)
        if (validated is OnlineSubtitleDownloadResult.Success) {
            putCache(
                cacheKey,
                CachedSubtitleEntry(
                    utf8Bytes = validated.subtitle.utf8Bytes,
                    detectedLanguage = validated.subtitle.detectedLanguage,
                ),
            )
        }
        return validated
    }

    private suspend fun putCache(key: String, entry: CachedSubtitleEntry) {
        val size = entry.utf8Bytes.size
        if (size > MAX_CACHE_TOTAL_BYTES) return
        cacheLock.withLock {
            byteCache.remove(key)?.let { old -> totalCachedBytes -= old.utf8Bytes.size }
            while (byteCache.size >= MAX_CACHE_ENTRIES || totalCachedBytes + size > MAX_CACHE_TOTAL_BYTES) {
                val eldestKey = byteCache.keys.firstOrNull() ?: break
                val removed = byteCache.remove(eldestKey) ?: break
                totalCachedBytes -= removed.utf8Bytes.size
            }
            byteCache[key] = entry
            totalCachedBytes += size
        }
    }

    private sealed interface SearchLoopEvent {
        data class SourceDone(
            val source: OnlineSubtitleSource,
            val result: Result<List<OnlineSubtitleCandidate>>,
        ) : SearchLoopEvent

        data object GraceExpired : SearchLoopEvent
        data object OverallTimeout : SearchLoopEvent
    }

    private class CachedSubtitleEntry(
        val utf8Bytes: ByteArray,
        val detectedLanguage: String?,
    )

    companion object {
        private const val TAG = "OnlineSubtitles"
        private const val SOURCE_TIMEOUT_SLACK_MS = 2_000L
        private const val OVERALL_TIMEOUT_SLACK_MS = 5_000L
        private const val MAX_CACHE_ENTRIES = 16
        private const val MAX_CACHE_TOTAL_BYTES = 8 * 1024 * 1024
    }
}
