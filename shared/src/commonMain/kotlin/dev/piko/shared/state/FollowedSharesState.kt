package dev.piko.shared.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import io.github.nihildigit.pikpak.FollowedShare
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * 已关注的分享列表：按关注时间倒序展示用户关注的分享链接，支持分页加载与乐观取消关注。
 */
class FollowedSharesState(
    private val driveRepo: PikoDriveRepository,
    private val scope: CoroutineScope,
) {
    var shares by mutableStateOf<List<FollowedShare>>(emptyList())
        private set
    var totalCount by mutableIntStateOf(0)
        private set
    var isLoading by mutableStateOf(true)
        private set
    var isRefreshing by mutableStateOf(false)
        private set
    var isLoadingMore by mutableStateOf(false)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set

    private var nextPageToken by mutableStateOf("")
    val hasMore: Boolean get() = nextPageToken.isNotEmpty()

    var loadMoreFailed by mutableStateOf(false)
        private set

    val canAutoLoadMore: Boolean
        get() = hasMore && !loadMoreFailed && !isLoadingMore && !isLoading && !isRefreshing

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var pageJob: Job? = null
    private var pageGeneration = 0L
    private var unfollowSeq = 0L
    private val unfollowingIds = HashSet<String>()
    private val unfollowedAt = HashMap<String, Long>()

    private fun isExcludedByUnfollow(shareId: String, requestSeq: Long): Boolean =
        shareId in unfollowingIds || (unfollowedAt[shareId]?.let { it > requestSeq } == true)

    fun load(refresh: Boolean = false) {
        if (refresh) isRefreshing = true else isLoading = true
        pageJob?.cancel()
        isLoadingMore = false
        loadMoreFailed = false
        val generation = ++pageGeneration
        val requestSeq = unfollowSeq
        pageJob = scope.launch {
            try {
                driveRepo.followedShares()
                    .logFailure(TAG, "Failed to load followed shares (refresh=$refresh)")
                    .onSuccess { page ->
                        shares = page.shares
                            .filter { it.shareId.isNotEmpty() && !isExcludedByUnfollow(it.shareId, requestSeq) }
                            .distinctBy { it.shareId }
                        totalCount = maxOf(page.followCount, shares.size)
                        nextPageToken = page.nextPageToken
                        loadError = null
                    }
                    .onFailure {
                        loadError = tr("读取已关注分享失败", "Failed to load followed shares", "フォロー中の共有を読み込めませんでした", "팔로우한 공유를 불러오지 못했습니다", "讀取已關注分享失敗")
                        _messages.tryEmit(tr("加载失败", "Failed to load", "読み込みに失敗しました", "불러오지 못했습니다", "載入失敗"))
                    }
            } finally {
                if (pageGeneration == generation) {
                    isLoading = false
                    isRefreshing = false
                }
            }
        }
    }

    fun loadMore() {
        if (!hasMore || isLoadingMore || isLoading || isRefreshing) return
        isLoadingMore = true
        loadMoreFailed = false
        val token = nextPageToken
        val generation = ++pageGeneration
        val requestSeq = unfollowSeq
        pageJob = scope.launch {
            try {
                driveRepo.followedShares(pageToken = token)
                    .logFailure(TAG, "Failed to load next page of followed shares")
                    .onSuccess { page ->
                        val known = shares.mapTo(HashSet()) { it.shareId }
                        val incoming = page.shares
                            .filter { it.shareId.isNotEmpty() && it.shareId !in known && !isExcludedByUnfollow(it.shareId, requestSeq) }
                            .distinctBy { it.shareId }
                        shares = shares + incoming
                        totalCount = maxOf(page.followCount, shares.size)
                        nextPageToken = page.nextPageToken
                    }
                    .onFailure { loadMoreFailed = true }
            } finally {
                if (pageGeneration == generation) {
                    isLoadingMore = false
                }
            }
        }
    }

    suspend fun locateSavedItemId(share: FollowedShare): String? =
        driveRepo.findSavedShareItemId(share.shareId, share.shareName)

    fun unfollow(share: FollowedShare) {
        val id = share.shareId
        if (id.isEmpty() || id in unfollowingIds) return
        val before = shares
        val seq = ++unfollowSeq
        unfollowingIds += id
        unfollowedAt[id] = seq
        shares = shares.filterNot { it.shareId == id }
        totalCount = (totalCount - 1).coerceAtLeast(shares.size)
        scope.launch {
            val masked = maskShareId(id)
            try {
                driveRepo.unfollowShare(id)
                    .logFailure(TAG, "Failed to unfollow share [$masked]")
                    .onSuccess {
                        PikoLog.i(TAG, "Unfollowed share [$masked]")
                        _messages.tryEmit(tr("已取消关注", "Unfollowed share", "フォローを解除しました", "팔로우를 취소했습니다", "已取消關注"))
                    }
                    .onFailure {
                        if (unfollowedAt[id] == seq) unfollowedAt.remove(id)
                        shares = reinsertRemoved(shares, before, setOf(id)) { it.shareId }
                        totalCount = (totalCount + 1).coerceAtLeast(shares.size)
                        _messages.tryEmit(tr("取消关注失败", "Failed to unfollow share", "フォローを解除できませんでした", "팔로우를 취소하지 못했습니다", "取消關注失敗"))
                    }
            } finally {
                unfollowingIds -= id
            }
        }
    }

    private companion object {
        const val TAG = "FollowedShares"

        fun maskShareId(id: String): String = if (id.length <= 6) "***" else "${id.take(4)}…"
    }
}
