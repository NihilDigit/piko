package dev.piko.shared.media.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.media.subtitle.DownloadedSubtitle
import dev.piko.shared.media.subtitle.OnlineSubtitleCandidate
import dev.piko.shared.media.subtitle.OnlineSubtitleDownloadResult
import dev.piko.shared.media.subtitle.OnlineSubtitleKeywordExtractor
import dev.piko.shared.media.subtitle.OnlineSubtitleQuery
import dev.piko.shared.media.subtitle.OnlineSubtitleService
import dev.piko.shared.media.subtitle.OnlineSubtitleSource
import dev.piko.shared.media.subtitle.SourceSearchStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class OnlineSubtitleSearchState(
    private val service: OnlineSubtitleService,
    private val scope: CoroutineScope,
    val videoFileId: String,
    private val rawFileName: String,
    gcid: String?,
    durationMillis: Long,
    private val debounceMillis: Long = DEFAULT_DEBOUNCE_MILLIS,
) {
    private val initialExtracted = OnlineSubtitleKeywordExtractor.extract(rawFileName)
    private var latestGcid: String? = gcid
    private var latestDurationMillis: Long = durationMillis
    private var userModifiedKeyword = false

    var keyword by mutableStateOf(initialExtracted.keyword)
        private set
    var extractedCode by mutableStateOf(initialExtracted.extractedCode)
        private set
    var candidates by mutableStateOf<List<OnlineSubtitleCandidate>>(emptyList())
        private set
    var sourceStatuses by mutableStateOf<Map<OnlineSubtitleSource, SourceSearchStatus>>(emptyMap())
        private set
    var isSearching by mutableStateOf(false)
        private set
    var downloadingCandidateId by mutableStateOf<String?>(null)
        private set
    var actionError by mutableStateOf<String?>(null)
        private set

    private var currentSearchSeq = 0L
    private var searchJob: Job? = null
    private var debounceJob: Job? = null
    private var downloadJob: Job? = null
    private var disposed = false

    init {
        if (keyword.isNotBlank() || !latestGcid.isNullOrBlank()) {
            searchNow()
        }
    }

    fun updateVideoMetadata(gcid: String?, durationMillis: Long) {
        if (disposed) return
        val gcidBecameAvailable = latestGcid.isNullOrBlank() && !gcid.isNullOrBlank()
        latestGcid = gcid
        if (durationMillis > 0L) {
            latestDurationMillis = durationMillis
        }
        if (gcidBecameAvailable && !userModifiedKeyword) {
            searchNow()
        }
    }

    fun onKeywordChanged(newKeyword: String) {
        userModifiedKeyword = true
        keyword = newKeyword
        extractedCode = OnlineSubtitleKeywordExtractor.extract(newKeyword).extractedCode
        actionError = null
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(debounceMillis)
            searchNow()
        }
    }

    fun searchNow() {
        if (disposed) return
        debounceJob?.cancel()
        searchJob?.cancel()

        val trimmedKeyword = keyword.trim()
        val effectiveCode = OnlineSubtitleKeywordExtractor.extract(trimmedKeyword).extractedCode
        extractedCode = effectiveCode
        actionError = null

        val seq = ++currentSearchSeq
        val query = OnlineSubtitleQuery(
            rawFileName = rawFileName,
            keyword = trimmedKeyword,
            extractedCode = effectiveCode,
            gcid = latestGcid,
            cid = null,
            durationMillis = latestDurationMillis,
        )

        isSearching = true
        searchJob = scope.launch {
            service.search(query = query, searchSeq = seq).collect { update ->
                if (disposed || update.searchSeq != currentSearchSeq) return@collect
                candidates = update.candidates
                sourceStatuses = update.sourceStatuses
                isSearching = !update.isComplete
            }
        }
    }

    fun selectCandidate(
        candidate: OnlineSubtitleCandidate,
        onReady: (forFileId: String, DownloadedSubtitle) -> Unit,
    ) {
        if (disposed) return
        downloadJob?.cancel()
        actionError = null
        downloadingCandidateId = candidate.id
        downloadJob = scope.launch {
            try {
                when (val result = service.downloadAndValidate(candidate)) {
                    is OnlineSubtitleDownloadResult.Success -> {
                        if (!disposed) {
                            onReady(videoFileId, result.subtitle)
                        }
                    }
                    is OnlineSubtitleDownloadResult.RejectedBadSubtitle -> {
                        if (!disposed) actionError = result.reason
                    }
                    is OnlineSubtitleDownloadResult.Failed -> {
                        if (!disposed) actionError = result.message
                    }
                }
            } finally {
                if (downloadingCandidateId == candidate.id) {
                    downloadingCandidateId = null
                }
            }
        }
    }

    fun clearError() {
        actionError = null
    }

    fun dispose() {
        disposed = true
        debounceJob?.cancel()
        searchJob?.cancel()
        downloadJob?.cancel()
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MILLIS = 1_000L
    }
}
