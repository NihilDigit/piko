package dev.piko.shared.media.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.testing.FakePikPakCloud
import dev.piko.shared.media.testing.RecordedPositions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 共用取流策略的行为冒烟。两端的播放器都跑这同一份策略，所以这里一次覆盖两端：
 * 续播、放到末尾归零、本地优先、开播失败的换源顺序、播放中断的退避重连。
 *
 * 后端是假的，只记录被要求打开什么、从哪里开始，并按脚本回事件；仓库、代理与
 * SDK 是真的，云端是 [FakePikPakCloud]。
 */
class PlayerScreenStateSmokeTest {
    private val stateThread = Executors.newSingleThreadExecutor { Thread(it, "player-state") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + stateThread)
    private val positions = RecordedPositions()
    private val cloud = FakePikPakCloud(
        origin = FakePikPakCloud.payload(1024 * 1024),
        transcode = FakePikPakCloud.payload(512 * 1024),
    )
    private val repository = PikoMediaRepository(cloud.provider, positions.preferences)
    private val backend = FakeBackend()

    @AfterTest
    fun tearDown() {
        scope.coroutineContext.job.cancel()
        stateThread.close()
    }

    private suspend fun newState(resolveLocalPath: suspend (String, String?) -> String? = { _, _ -> null }) =
        withContext(stateThread) {
            PlayerScreenState(
                repository = repository,
                backend = backend,
                scope = scope,
                initialFileId = "f1",
                initialFileName = cloud.fileName,
                resolveLocalPath = resolveLocalPath,
                recoveryDelaysMillis = longArrayOf(20L, 40L, 80L),
            ).apply {
                // 与两端调用方一致：列表总会填一次。不填时第一次打开要等满播放列表的超时
                playlist = emptyList()
            }
        }

    /** 离开播放器：作用域取消时补写续播位置。 */
    private suspend fun leavePlayer(state: PlayerScreenState) {
        withContext(stateThread) { state.release() }
        scope.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun resumesFromSavedPositionAndPersistsOnLeave() = runBlocking {
        positions.saved["f1"] = 120_000L
        val state = newState()

        val opened = backend.awaitOpens(1).single()
        assertIs<PlaybackTarget.Url>(opened.target)
        assertTrue(opened.target.url.startsWith("http://127.0.0.1:"), "云端文件应当经本机代理播放")
        assertEquals(120_000L, opened.startMillis)
        assertEquals(120_000L, state.resumedFromMillis)

        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 130_000L, durationMillis = 600_000L)
        leavePlayer(state)

        assertEquals(130_000L, positions.saved["f1"])
    }

    @Test
    fun unverifiedInitialSeekNearZeroDoesNotClobberSavedResumePosition() = runBlocking {
        positions.saved["f1"] = 8_185_177L
        val state = newState()

        val opened = backend.awaitOpens(1).single()
        assertEquals(8_185_177L, opened.startMillis)

        // 模拟容器尾部索引读取失败：后端丢失初始 seek，duration=0 并从 0:00 附近输出前几秒画面
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 6_260L, durationMillis = 0L)

        // 此时切档或重连仍须携带原续播点，离开播放器也绝不能用 6_260 ms 覆盖 8_185_177 ms
        withContext(stateThread) { state.retry() }
        val retried = backend.awaitOpens(2)[1]
        assertEquals(8_185_177L, retried.startMillis)

        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 6_260L, durationMillis = 0L)
        leavePlayer(state)

        assertEquals(8_185_177L, positions.saved["f1"])
    }

    @Test
    fun endOfFileResetsTheResumePosition() = runBlocking {
        positions.saved["f1"] = 120_000L
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 595_000L, durationMillis = 600_000L)
        backend.emit(PlaybackBackendEvent.Ended)
        eventually("播放结束后续播位置归零") { positions.saved["f1"] == 0L }

        // 最后十秒内离开，也不能把片尾记成续播点
        leavePlayer(state)
        assertEquals(0L, positions.saved["f1"])
    }

    @Test
    fun completedLocalCopyIsPlayedWithoutTouchingTheCloud() = runBlocking {
        val state = newState { _, _ -> "/downloads/movie.mkv" }

        val opened = backend.awaitOpens(1).single()
        assertEquals(PlaybackTarget.LocalFile("/downloads/movie.mkv"), opened.target)
        assertEquals(0, cloud.detailCalls.get(), "本地已有完整副本时不应再请求云端")
        assertTrue(state.isLocalPlayback)
        assertTrue(state.qualityOptions.isEmpty())
    }

    @Test
    fun failureBeforeFirstFrameFallsBackProxyThenDirectLinkThenTranscode() = runBlocking {
        val messages = CopyOnWriteArrayList<String>()
        backend.onOpen = { emit(PlaybackBackendEvent.Error("demuxer failed")) }
        val state = newState()
        scope.launch { state.messages.collect { messages += it } }

        val opens = backend.awaitOpens(3)
        assertTrue(opens[0].urlOrNull()!!.startsWith("http://127.0.0.1:"), "第一步：代理")
        assertTrue(
            opens[1].urlOrNull()!!.startsWith("https://${FakePikPakCloud.CDN_HOST}/origin/"),
            "第二步：同一份字节的直链，实际是 ${opens[1].target}",
        )
        assertTrue(opens[2].urlOrNull()!!.startsWith("http://127.0.0.1:"), "第三步：转码流仍经代理")
        eventually("三条路都失败后报错") { state.errorMessage != null }
        assertEquals("480P", state.currentQuality)
        assertEquals(1, messages.count { "转码" in it })

        // 走完三级就停下，不能在失败之间来回打转
        delay(200)
        assertEquals(3, backend.opens.size)
    }

    @Test
    fun midPlaybackFailureReconnectsFromTheSamePositionWithBackoff() = runBlocking {
        backend.onOpen = {
            emit(PlaybackBackendEvent.Ready)
            progress(positionMillis = 50_000L, durationMillis = 600_000L)
            emit(PlaybackBackendEvent.Error("connection reset"))
        }
        val state = newState()

        // 首次打开加三次退避重连，之后才把错误交给用户
        val opens = backend.awaitOpens(4, timeoutMillis = 20_000)
        opens.drop(1).forEach { reconnect ->
            assertTrue(reconnect.urlOrNull()!!.startsWith("http://127.0.0.1:"), "重连应当原路走代理，不是换源")
            assertEquals(50_000L, reconnect.startMillis, "重连应当从断点续上")
        }
        eventually("退避用尽后报错") { state.errorMessage != null }
        delay(200)
        assertEquals(4, backend.opens.size)
    }

    @Test
    fun releaseDrainsAsyncBackendStopBeforeClosingProxyStream() = runBlocking {
        backend.requiresAsyncStopDrain = true
        val drainGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val drainEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        backend.onStopDrain = {
            drainEntered.complete(Unit)
            drainGate.await()
        }
        val state = newState()
        val proxyUrl = assertNotNull(backend.awaitOpens(1).single().urlOrNull())

        withContext(stateThread) { state.release() }
        drainEntered.await()
        assertTrue(backend.stopCalls > 0, "release() 应当先停止后端")

        // 后端异步卸载输入期间（例如 libmpv demuxer 正在退出），本机回环代理会话必须保持可读而非提前 404
        val statusDuringDrain = java.net.URI(proxyUrl).toURL().openConnection().let { conn ->
            (conn as java.net.HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2_000
                readTimeout = 2_000
            }.useCode()
        }
        assertEquals(200, statusDuringDrain, "后端尚未完成停止排空前代理会话不应提前关闭")
        assertEquals(503, dev.piko.shared.media.testing.request(proxyUrl).status,
            "排空之前应已撤回传输需求，但不能注销 URL")

        drainGate.complete(Unit)
        eventually("后端排空完成后代理会话关闭并返回 404") {
            val code = java.net.URI(proxyUrl).toURL().openConnection().let { conn ->
                (conn as java.net.HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 2_000
                    readTimeout = 2_000
                }.useCode()
            }
            code == 404
        }
    }

    @Test
    fun cancellingReloadDuringStopDrainNeverLeaksDetachedProxyStream() = runBlocking<Unit> {
        backend.requiresAsyncStopDrain = true
        val drainEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val drainBlock = kotlinx.coroutines.CompletableDeferred<Unit>()
        var blockNextStop = false
        backend.onStopDrain = {
            if (blockNextStop) {
                drainEntered.complete(Unit)
                drainBlock.await()
            }
        }
        val state = newState()
        val firstProxyUrl = assertNotNull(backend.awaitOpens(1).single().urlOrNull())

        blockNextStop = true
        withContext(stateThread) { state.retry() }
        drainEntered.await()

        // 排空尚未结束时立即触发下一次 reload（取消上一轮 prepareJob），旧代理流必须在 finally 中安全关闭，绝不泄漏
        blockNextStop = false
        withContext(stateThread) { state.retry() }
        assertEquals(200, dev.piko.shared.media.testing.request(firstProxyUrl, "HEAD").status)
        assertEquals(503, dev.piko.shared.media.testing.request(firstProxyUrl).status)
        drainBlock.complete(Unit)
        eventually("取消排空后旧代理会话仍被可靠关闭并返回 404") {
            val code = java.net.URI(firstProxyUrl).toURL().openConnection().let { conn ->
                (conn as java.net.HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 2_000
                    readTimeout = 2_000
                }.useCode()
            }
            code == 404
        }
        backend.awaitOpens(2)
    }

    @Test
    fun transcodeQualitySwitchUsesStreamTsAndPrewarmsHeadMidpointAndTail() = runBlocking {
        val state = newState()
        val firstOpen = backend.awaitOpens(1).single()
        val firstUrl = assertIs<PlaybackTarget.Url>(firstOpen.target)
        assertTrue(firstUrl.url.endsWith("/media.mkv"), "原画代理 URL 应保留原始扩展名后缀: ${firstUrl.url}")
        assertEquals(false, firstUrl.isMpegTsTranscode)
        assertEquals(1024L * 1024L, state.mediaInfo?.sizeBytes)

        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 180_000L, durationMillis = 600_000L)
        withContext(stateThread) { state.selectQuality("480P") }

        val secondOpen = backend.awaitOpens(2)[1]
        val secondUrl = assertIs<PlaybackTarget.Url>(secondOpen.target)
        assertTrue(secondUrl.url.endsWith("/media.ts"), "转码代理 URL 应携带 .ts 扩展名供 FFmpeg 直接识别 mpegts: ${secondUrl.url}")
        assertEquals(true, secondUrl.isMpegTsTranscode)
        assertEquals(180_000L, secondOpen.startMillis)
        assertEquals(512L * 1024L, state.mediaInfo?.sizeBytes)
        assertEquals(1024L * 1024L, state.mediaInfo?.originalSizeBytes, "播放转码流时仍须保留原画文件大小供 ABR 计算原画码率")

        val block = 256L * 1024L
        assertEquals(
            listOf(0L until block),
            repository.playbackPrewarmRanges(streamSize = 10L * block, isOrigin = true, startPositionMillis = 180_000L, durationMillis = 600_000L),
        )
        assertEquals(
            listOf(0L until block),
            repository.playbackPrewarmRanges(streamSize = 10L * block, isOrigin = false, startPositionMillis = 0L, durationMillis = 600_000L),
        )
        assertEquals(
            listOf(
                0L until 2L * block,
                3L * block until 4L * block,
                9L * block until 10L * block,
            ),
            repository.playbackPrewarmRanges(streamSize = 10L * block, isOrigin = false, startPositionMillis = 180_000L, durationMillis = 600_000L),
        )
    }

    @Test
    fun releaseDrainsOnMainDispatcherWithoutOffThreadStop() = runBlocking {
        backend.requiresAsyncStopDrain = true
        val state = newState()
        val opened = backend.awaitOpens(1).single()
        val proxyUrl = assertNotNull(opened.urlOrNull())

        val afterClosed = kotlinx.coroutines.CompletableDeferred<Unit>()
        withContext(stateThread) {
            state.release { afterClosed.complete(Unit) }
        }
        afterClosed.await()

        // 排空关闭完成后回环代理端点已注销（404），且全过程未在 IO 线程裸调 stop()
        val code = java.net.URI(proxyUrl).toURL().openConnection().let { (it as java.net.HttpURLConnection).useCode() }
        assertEquals(404, code)
        assertTrue(backend.stopCalls >= 2)
    }

    @Test
    fun openKeepsUnknownBufferNullWithoutMidOpenEpochBumpAndSeekDropsStaleFeedback() = runBlocking {
        backend.simulateNativeGenerations = true
        val state = newState()
        backend.awaitOpens(1)
        val active = assertNotNull(state.prepared)

        // 1. 开播尚未采样到真实缓冲前 bufferedDuration 必须为 null（绝不能伪装成 0ms），且 backend.open 内部 generation 0->1 不触发二次递增
        val initialIntent = active.demand.intent
        assertEquals(1L, initialIntent.epoch)
        assertEquals(io.github.nihildigit.pikpak.ServiceIntent.WAITING, initialIntent.service)
        kotlin.test.assertNull(assertNotNull(initialIntent.playbackSample).bufferedDuration)

        // 2. 出首帧进入稳态播放并上报 native generation=1 的真实缓冲读数，重映射到同一 epoch=1
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 5_000L, durationMillis = 600_000L)
        val clock = kotlin.time.TestTimeSource()
        backend.publishBuffer(
            io.github.nihildigit.pikpak.PlaybackBufferSnapshot(
                generation = 1L,
                bufferedDuration = kotlin.time.Duration.parse("4s"),
                sampledAt = clock.markNow(),
            ),
        )
        eventually("首帧后稳态意图与缓冲样本生效") {
            val cur = active.demand.intent
            cur.service == io.github.nihildigit.pikpak.ServiceIntent.PLAYING &&
                cur.playbackSample?.bufferedDuration == kotlin.time.Duration.parse("4s")
        }
        assertEquals(1L, active.demand.intent.epoch)

        // 3. 用户主动 seekTo：立即递增至 epoch=2、清空旧缓冲读数为 null，并丢弃迟到的 generation=1 旧样本
        withContext(stateThread) {
            state.seekTo(240_000L)
            Snapshot.sendApplyNotifications()
        }
        assertEquals(2L, active.demand.intent.epoch)
        assertEquals(io.github.nihildigit.pikpak.ServiceIntent.WAITING, active.demand.intent.service)
        kotlin.test.assertNull(assertNotNull(active.demand.intent.playbackSample).bufferedDuration)

        backend.publishBuffer(
            io.github.nihildigit.pikpak.PlaybackBufferSnapshot(
                generation = 1L,
                bufferedDuration = kotlin.time.Duration.parse("15s"),
                sampledAt = clock.markNow(),
            ),
        )
        kotlin.test.assertNull(assertNotNull(active.demand.intent.playbackSample).bufferedDuration, "定位前的过期缓冲样本必须被丢弃")

        // 4. 定位后的新世代 generation=2 样本干净映射到 epoch=2，不产生额外 epoch 抖动；暂停时立即收起投机预算
        backend.publishBuffer(
            io.github.nihildigit.pikpak.PlaybackBufferSnapshot(
                generation = 2L,
                bufferedDuration = kotlin.time.Duration.parse("3s"),
                sampledAt = clock.markNow(),
            ),
        )
        eventually("定位后新世代缓冲样本被接纳") {
            active.demand.intent.playbackSample?.bufferedDuration == kotlin.time.Duration.parse("3s")
        }
        assertEquals(2L, active.demand.intent.epoch)

        withContext(stateThread) {
            backend.positionMillis = 241_000L
            backend.isPlaying = false
            Snapshot.sendApplyNotifications()
        }
        eventually("暂停后切换为 PAUSED 且清零缓冲预算") {
            active.demand.intent.service == io.github.nihildigit.pikpak.ServiceIntent.PAUSED &&
                active.demand.intent.bufferBudget.maxReadAheadBytes == 0L
        }
        leavePlayer(state)
    }

    @Test
    fun preparePlaybackConfiguresWaitingBurstBudgetAndCancelsPrewarmOnSeek() = runBlocking {
        backend.simulateNativeGenerations = true
        val state = newState()
        backend.awaitOpens(1)
        val active = assertNotNull(state.prepared)

        assertTrue(
            active.defaultBufferBudget.waitingReadAheadBytes >= dev.piko.shared.media.PLAYBACK_WAITING_READ_AHEAD_FLOOR_BYTES,
            "全屏播放应配置至少 2.5 MiB 的 WAITING 突发预读窗口，实际为 ${active.defaultBufferBudget.waitingReadAheadBytes}",
        )
        assertEquals(
            active.defaultBufferBudget.waitingReadAheadBytes,
            active.demand.intent.bufferBudget.waitingReadAheadBytes,
        )

        val syntheticPrewarm = kotlinx.coroutines.Job()
        active.attachPrewarmJob(syntheticPrewarm)
        assertTrue(syntheticPrewarm.isActive, "初始绑定后挂载的预热任务应保持存活")

        withContext(stateThread) {
            state.seekTo(120_000L)
            Snapshot.sendApplyNotifications()
        }
        assertTrue(syntheticPrewarm.isCancelled, "用户 seek 推进世代后必须立即取消启动预热任务")
        assertEquals(
            active.defaultBufferBudget.waitingReadAheadBytes,
            active.demand.intent.bufferBudget.waitingReadAheadBytes,
            "seek 后的 WAITING 意图必须继续携带 waitingReadAheadBytes 突发窗口",
        )
        leavePlayer(state)
    }

    @Test
    fun releaseFlushesCloudPlayHistoryEvenWhenBackendStopZeroesDuration() = runBlocking {
        // 服务端 metadata 不带时长（durationSeconds=0），时长完全依赖后端；且模拟真实后端 stop() 立即将 durationMillis 清零
        val zeroDurCloud = FakePikPakCloud(
            origin = FakePikPakCloud.payload(1024 * 1024),
            transcode = FakePikPakCloud.payload(512 * 1024),
            durationSeconds = 0,
        )
        val syncPositions = RecordedPositions(syncPlayHistory = true)
        val syncRepo = PikoMediaRepository(zeroDurCloud.provider, syncPositions.preferences)
        backend.zeroDurationOnStop = true

        val state = withContext(stateThread) {
            PlayerScreenState(
                repository = syncRepo,
                backend = backend,
                scope = scope,
                initialFileId = "f1",
                initialFileName = zeroDurCloud.fileName,
            ).apply { playlist = emptyList() }
        }
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 130_000L, durationMillis = 600_000L)

        leavePlayer(state)
        syncRepo.flushPlayHistory(timeoutMillis = 3_000L)

        assertEquals(130_000L, syncPositions.saved["f1"])
        assertEquals(1, zeroDurCloud.playEvents.size, "Closing must report cloud play history using cached duration before stop() zeroes it")
        assertEquals("f1", zeroDurCloud.playEvents[0].fileId)
        assertEquals(130L, zeroDurCloud.playEvents[0].playSeconds)
        assertEquals(600L, zeroDurCloud.playEvents[0].playDuration)
    }

    @Test
    fun closingDuringQualitySwitchReloadPreservesAccumulatedProgress() = runBlocking {
        positions.syncPlayHistoryFlow.value = true
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 180_000L, durationMillis = 600_000L)

        // 切换画质重新打开 480P，但新流尚未出首帧（startedThisAttempt=false, resumePositionVerified=false）即关闭播放器
        withContext(stateThread) { state.selectQuality("480P") }
        backend.awaitOpens(2)
        leavePlayer(state)
        repository.flushPlayHistory(timeoutMillis = 3_000L)

        assertEquals(180_000L, positions.saved["f1"], "Local progress accumulated before quality reload must not be lost")
        assertTrue(
            cloud.playEvents.any { it.fileId == "f1" && it.playSeconds == 180L && it.playDuration == 600L },
            "Cloud play history must retain verified progress when closing during quality reload, got: ${cloud.playEvents}",
        )
    }

    @Test
    fun preReadyPositionUpdateStillVerifiesResumeAndReportsProgress() = runBlocking {
        positions.syncPlayHistoryFlow.value = true
        positions.saved["f1"] = 120_000L
        val state = newState()
        backend.awaitOpens(1)

        // 模拟后端在 Ready 事件之前就先把位置与时长推进到续播落点，之后不再变动位置
        backend.progress(positionMillis = 120_500L, durationMillis = 600_000L)
        backend.emit(PlaybackBackendEvent.Ready)
        delay(150)

        withContext(stateThread) { state.pause() }
        repository.flushPlayHistory(timeoutMillis = 3_000L)

        assertTrue(
            cloud.playEvents.any { it.fileId == "f1" && it.playSeconds == 120L && it.playDuration == 600L },
            "Pre-Ready position update must verify resume once Ready arrives, got: ${cloud.playEvents}",
        )
        leavePlayer(state)
    }

    @Test
    fun switchToImmediatelyFollowedByCloseStillReportsPreviousEpisode() = runBlocking {
        positions.syncPlayHistoryFlow.value = true
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 95_000L, durationMillis = 600_000L)

        // 切集后立刻关闭窗口并取消播放器 UI scope：上一集进度仍须经仓库级队列可靠提交
        withContext(stateThread) {
            state.switchTo("f2", "ep2.mkv")
        }
        leavePlayer(state)
        repository.flushPlayHistory(timeoutMillis = 3_000L)

        assertEquals(95_000L, positions.saved["f1"])
        assertTrue(
            cloud.playEvents.any { it.fileId == "f1" && it.playSeconds == 95L && it.playDuration == 600L },
            "Previous episode report must survive immediate player close after switchTo, got: ${cloud.playEvents}",
        )
    }

    @Test
    fun switchingAccountBeforeClosingPlayerReportsHistoryToOriginalSessionAccount() = runBlocking {
        val cloudA = FakePikPakCloud(origin = FakePikPakCloud.payload(1024 * 1024))
        val cloudB = FakePikPakCloud(origin = FakePikPakCloud.payload(1024 * 1024))
        val currentClientFlow = kotlinx.coroutines.flow.MutableStateFlow(cloudA.provider.currentClient.value)
        val switchableProvider = object : dev.piko.shared.data.PikoClientProvider {
            override val currentClient: kotlinx.coroutines.flow.StateFlow<io.github.nihildigit.pikpak.PikPakClient?> = currentClientFlow
        }
        val syncPositions = RecordedPositions(syncPlayHistory = true)
        val switchableRepo = PikoMediaRepository(switchableProvider, syncPositions.preferences)

        val state = withContext(stateThread) {
            PlayerScreenState(
                repository = switchableRepo,
                backend = backend,
                scope = scope,
                initialFileId = "f1",
                initialFileName = cloudA.fileName,
            ).apply { playlist = emptyList() }
        }
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 150_000L, durationMillis = 600_000L)

        // 用户先切换登录账号至 B，随后关闭旧播放器：最终播放历史必须上报给开播时归属的账号 A，绝不污染账号 B
        currentClientFlow.value = cloudB.provider.currentClient.value
        leavePlayer(state)
        switchableRepo.flushPlayHistory(timeoutMillis = 3_000L)

        assertTrue(
            cloudA.playEvents.any { it.fileId == "f1" && it.playSeconds == 150L && it.playDuration == 600L },
            "Original account A must receive final play history report, got: ${cloudA.playEvents}",
        )
        assertTrue(cloudB.playEvents.isEmpty(), "Switched-to account B must never receive old session play history: ${cloudB.playEvents}")
    }

    @Test
    fun endedWithLaggingBackendPositionNeverOverwritesZeroResetOrCompletedHistory() = runBlocking {
        positions.syncPlayHistoryFlow.value = true
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        // 模拟 EOF 时后端最后一次上报的 positionMillis 仍滞后在距片尾 >10s 处（580s / 600s）
        backend.progress(positionMillis = 580_000L, durationMillis = 600_000L)
        backend.emit(PlaybackBackendEvent.Ended)

        leavePlayer(state)
        repository.flushPlayHistory(timeoutMillis = 3_000L)

        assertEquals(0L, positions.saved["f1"], "Ended reset to 0ms must not be overwritten by lagging backend position on close")
        assertEquals(600L, cloud.playEvents.lastOrNull { it.fileId == "f1" }?.playSeconds, "Completed play history must stay at full duration")
    }

    @Test
    fun seekBufferingStallDoesNotTriggerFalseAutoQualityDowngrade() = runBlocking {
        backend.simulateNativeGenerations = true
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)
        backend.progress(positionMillis = 30_000L, durationMillis = 600_000L)
        assertEquals(dev.piko.shared.media.ORIGINAL_QUALITY, state.autoResolvedQuality)

        // 发起拖动定位并保持后端处于 seek 缓冲等待态 4.5s（超过稳态 3s 卡顿降档阈值）
        withContext(stateThread) {
            state.seekTo(300_000L)
            Snapshot.sendApplyNotifications()
        }
        delay(4_500L)

        assertEquals(1, backend.opens.size, "Buffering caused by active seek must not trigger ABR stall downgrade")
        assertEquals(dev.piko.shared.media.ORIGINAL_QUALITY, state.autoResolvedQuality)
        leavePlayer(state)
    }

    @Test
    fun onlineSubtitlePersistsAcrossQualitySwitch() = runBlocking {
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)

        val srtBytes = "1\n00:00:01,000 --> 00:00:04,000\n在线字幕测试文本\n".encodeToByteArray()
        withContext(stateThread) {
            state.addOnlineSubtitle("f1", "ABP-123.srt", srtBytes, language = "chs")
        }
        eventually("在线字幕已挂载到播放后端") { backend.addedSubtitles.isNotEmpty() }
        val attached = backend.addedSubtitles.single()
        assertEquals("ABP-123.srt", attached.title)
        assertEquals("chs", attached.language)
        assertTrue(attached.url.startsWith("http://127.0.0.1:"))

        // 切换清晰度重开播放流，已挂载的在线字幕必须随 manualSubtitles 保留
        withContext(stateThread) {
            state.selectQuality("720P")
        }
        val opens = backend.awaitOpens(2)
        assertTrue(
            opens[1].subtitles.any { it.title == "ABP-123.srt" && it.language == "chs" },
            "Online subtitle must persist across quality switches, got: ${opens[1].subtitles}",
        )
        leavePlayer(state)
    }

    @Test
    fun subtitleDelayFormattingAndClamping() {
        assertEquals("0", formatMpvSubtitleDelaySeconds(0L))
        assertEquals("1.500", formatMpvSubtitleDelaySeconds(1_500L))
        assertEquals("-0.200", formatMpvSubtitleDelaySeconds(-200L))
        assertEquals("-1.050", formatMpvSubtitleDelaySeconds(-1_050L))
        assertEquals("600.000", formatMpvSubtitleDelaySeconds(999_999L))
        assertEquals("-600.000", formatMpvSubtitleDelaySeconds(-999_999L))

        assertEquals("0.0 s", formatSubtitleDelayDisplay(0L))
        assertEquals("+0.2 s", formatSubtitleDelayDisplay(200L))
        assertEquals("-1.5 s", formatSubtitleDelayDisplay(-1_500L))
        assertEquals("+1.0 s", formatSubtitleDelayDisplay(1_000L))

        assertEquals(SUBTITLE_DELAY_MAX_MILLIS, clampSubtitleDelayMillis(SUBTITLE_DELAY_MAX_MILLIS + 100L))
        assertEquals(SUBTITLE_DELAY_MIN_MILLIS, clampSubtitleDelayMillis(SUBTITLE_DELAY_MIN_MILLIS - 100L))
    }

    @Test
    fun subtitleDelayPersistsAcrossQualitySwitchAndResetsOnNewSubtitleAndFileSwitch() = runBlocking {
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)

        withContext(stateThread) {
            assertTrue(state.supportsSubtitleDelay)
            state.setSubtitleDelay(1_200L)
            state.shiftSubtitleDelay(-200L)
        }
        assertEquals(1_000L, state.subtitleDelayMillis)
        assertEquals(listOf(1_200L, 1_000L), backend.subtitleDelays.toList())

        // 切换清晰度重开播放流，字幕偏移应保留
        withContext(stateThread) {
            state.selectQuality("720P")
        }
        backend.awaitOpens(2)
        assertEquals(1_000L, state.subtitleDelayMillis)

        // 挂载新的在线字幕时，偏移归零
        val srtBytes = "1\n00:00:01,000 --> 00:00:04,000\n新挂载字幕\n".encodeToByteArray()
        withContext(stateThread) {
            state.addOnlineSubtitle("f1", "NEW-001.srt", srtBytes, language = "chs")
        }
        eventually("新字幕挂载后偏移归零") { state.subtitleDelayMillis == 0L && backend.addedSubtitles.isNotEmpty() }
        assertEquals(0L, backend.subtitleDelays.last())

        // 再次调节并切换下一集，偏移归零
        withContext(stateThread) {
            state.setSubtitleDelay(-800L)
            assertEquals(-800L, state.subtitleDelayMillis)
            state.playEntry(PlaylistEntry(fileId = "f2", name = "EP02.mkv", label = "EP02"))
        }
        assertEquals(0L, state.subtitleDelayMillis)
        assertEquals(0L, backend.subtitleDelays.last())
        leavePlayer(state)
    }

    @Test
    fun onlineSubtitleCalibrationAnchorPersistsAcrossQualitySwitch() = runBlocking {
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)

        val srtBytes = "1\n00:00:10,000 --> 00:00:13,000\n在线字幕锚点测试\n".encodeToByteArray()
        withContext(stateThread) {
            state.addOnlineSubtitle("f1", "ABP-123.srt", srtBytes, language = "chs")
        }
        eventually("在线字幕已挂载到播放后端") { backend.addedSubtitles.isNotEmpty() }
        val initialSub = backend.addedSubtitles.single()

        backend.publishSubtitleTracks(
            tracks = listOf(
                MediaTrack(
                    id = "1",
                    title = initialSub.title,
                    language = initialSub.language,
                    isExternal = true,
                    externalFilename = initialSub.url,
                ),
            ),
            selectedId = "1",
        )
        eventually("在线字幕校准会话已建立") { state.calibrationSession?.handle != null }

        backend.progress(positionMillis = 30_000L, durationMillis = 600_000L)
        withContext(stateThread) {
            state.addSubtitleCalibrationAnchor()
        }
        assertEquals(1, state.calibrationSession?.anchors?.size)

        // 模拟真实 mpv stop 清空轨道后自动/手动切清晰度重开
        backend.clearTracksOnStop = true
        withContext(stateThread) {
            state.selectQuality("720P")
        }
        val opens = backend.awaitOpens(2)
        val reopenedSub = opens[1].subtitles.firstOrNull { it.title == "ABP-123.srt" }
        assertNotNull(reopenedSub, "Reopened stream must retain online subtitle")
        assertTrue(reopenedSub.url != initialSub.url, "Reopened stream allocates a fresh inline proxy URL")

        backend.publishSubtitleTracks(
            tracks = listOf(
                MediaTrack(
                    id = "1",
                    title = reopenedSub.title,
                    language = reopenedSub.language,
                    isExternal = true,
                    externalFilename = reopenedSub.url,
                ),
            ),
            selectedId = "1",
        )
        eventually("切清晰度后在线字幕校准会话与锚点 1 仍完整保留") {
            val s = state.calibrationSession
            s != null && s.handle != null && s.anchors.size == 1
        }
        leavePlayer(state)
    }

    @Test
    fun onlineSubtitleAddedDuringPrepareIsMountedWhenStreamOpens() = runBlocking {
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)

        val drainGate = CompletableDeferred<Unit>()
        backend.requiresAsyncStopDrain = true
        backend.onStopDrain = { drainGate.await() }

        withContext(stateThread) {
            state.selectQuality("720P")
        }
        eventually("切换清晰度已触发 stopAndAwaitIdle") { backend.stopCalls >= 1 }

        val srtBytes = "1\n00:00:02,000 --> 00:00:05,000\n重开期间挂载的字幕\n".encodeToByteArray()
        withContext(stateThread) {
            state.addOnlineSubtitle("f1", "MID-PREP.srt", srtBytes, language = "chs")
        }
        delay(100)
        assertTrue(
            backend.addedSubtitles.isEmpty(),
            "Should not issue sub-add while backend is stopped/preparing, got: ${backend.addedSubtitles}",
        )

        drainGate.complete(Unit)
        val opens = backend.awaitOpens(2)
        assertTrue(
            opens[1].subtitles.any { it.title == "MID-PREP.srt" },
            "Subtitle added during prepare() must be included in backend.open subtitles: ${opens[1].subtitles}",
        )
        leavePlayer(state)
    }

    @Test
    fun togglingOnlineSubtitleOffAndBackOnPreservesCalibratedOffset() = runBlocking {
        val state = newState()
        backend.awaitOpens(1)
        backend.emit(PlaybackBackendEvent.Ready)

        val srtBytes = "1\n00:00:02,000 --> 00:00:05,000\n在线字幕开关保留偏移\n".encodeToByteArray()
        withContext(stateThread) {
            state.addOnlineSubtitle("f1", "TOGGLE-001.srt", srtBytes, language = "chs")
        }
        eventually("在线字幕已提交至 backend.addSubtitle") { backend.addedSubtitles.isNotEmpty() }
        val mounted = backend.addedSubtitles.last()
        val track = MediaTrack(
            id = "1",
            title = mounted.title,
            language = mounted.language,
            isExternal = true,
            externalFilename = mounted.url,
        )
        backend.publishSubtitleTracks(listOf(track), selectedId = "1")
        eventually("在线字幕校准会话已激活") { state.calibrationSession != null }

        withContext(stateThread) {
            state.setSubtitleDelay(1_500L)
        }
        eventually("偏移已调至 1500ms") { state.subtitleDelayMillis == 1_500L }

        // 模拟按 C 键隐藏字幕再重新开启同一条在线字幕
        withContext(stateThread) {
            state.selectSubtitleTrack(null)
        }
        backend.publishSubtitleTracks(listOf(track), selectedId = null)
        withContext(stateThread) {
            state.selectSubtitleTrack(track)
        }
        backend.publishSubtitleTracks(listOf(track), selectedId = "1")
        eventually("重新开启同一条在线字幕后 1500ms 偏移未丢失") {
            state.subtitleDelayMillis == 1_500L && state.calibrationSession?.effectiveOffsetB == 1_500L
        }
        leavePlayer(state)
    }

    private fun java.net.HttpURLConnection.useCode(): Int = try {
        responseCode
    } finally {
        disconnect()
    }

    private suspend fun eventually(what: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) =
        dev.piko.shared.smoke.awaitUntil(what, timeoutMillis, condition)

    private fun Opened.urlOrNull(): String? = (target as? PlaybackTarget.Url)?.url

    class Opened(
        val target: PlaybackTarget,
        val startMillis: Long,
        val subtitles: List<ExternalSubtitle> = emptyList(),
    )

    /** 按脚本回事件的假后端。位置变化后手动发快照通知，替代 Compose 帧时钟。 */
    private inner class FakeBackend : PlaybackBackend {
        override var playbackGeneration by mutableLongStateOf(0L)
        override var bufferSnapshot by mutableStateOf<io.github.nihildigit.pikpak.PlaybackBufferSnapshot?>(null)
        override var positionMillis by mutableLongStateOf(0L)
        override var durationMillis by mutableLongStateOf(0L)
        override val bufferedPositionMillis: Long = 0L
        override var isPlaying by mutableStateOf(true)
        override var isBuffering by mutableStateOf(false)
        override var subtitleTracks by mutableStateOf<List<MediaTrack>>(emptyList())
        override var selectedSubtitleTrackId by mutableStateOf<String?>(null)
        override val speed: Float = 1f
        override val supportsSpeed: Boolean = true
        override val aspectRatio: PlayerAspectRatio = PlayerAspectRatio.Fit
        override val videoAspect: Float? = null
        override val volume: Float? = null

        private val _events = MutableSharedFlow<PlaybackBackendEvent>(extraBufferCapacity = 64)
        override val events = _events.asSharedFlow()

        val opens = CopyOnWriteArrayList<Opened>()
        val addedSubtitles = CopyOnWriteArrayList<ExternalSubtitle>()
        val subtitleDelays = CopyOnWriteArrayList<Long>()
        override val canAddSubtitle: Boolean = true
        override val supportsSubtitleDelay: Boolean = true
        var clearTracksOnStop: Boolean = false
        override fun addSubtitle(subtitle: ExternalSubtitle) {
            addedSubtitles += subtitle
        }
        override fun selectSubtitleTrack(id: String?) {
            selectedSubtitleTrackId = id
        }
        override fun setSubtitleDelay(delayMillis: Long) {
            subtitleDelays += delayMillis
        }
        var onOpen: suspend FakeBackend.() -> Unit = {}
        var simulateNativeGenerations: Boolean = false
        var zeroDurationOnStop: Boolean = false
        override var requiresAsyncStopDrain: Boolean = false
        @Volatile var stopCalls: Int = 0
        var onStopDrain: suspend () -> Unit = {}

        fun emit(event: PlaybackBackendEvent) {
            check(_events.tryEmit(event))
        }

        suspend fun publishBuffer(snapshot: io.github.nihildigit.pikpak.PlaybackBufferSnapshot?) {
            withContext(stateThread) {
                if (simulateNativeGenerations && snapshot?.bufferedDuration != null && snapshot.generation == playbackGeneration) {
                    isBuffering = false
                }
                bufferSnapshot = snapshot
                Snapshot.sendApplyNotifications()
            }
            delay(50)
        }

        suspend fun publishSubtitleTracks(tracks: List<MediaTrack>, selectedId: String?) {
            withContext(stateThread) {
                subtitleTracks = tracks
                selectedSubtitleTrackId = selectedId
                Snapshot.sendApplyNotifications()
            }
            delay(40)
        }

        suspend fun progress(positionMillis: Long, durationMillis: Long) {
            withContext(stateThread) {
                this@FakeBackend.positionMillis = positionMillis
                this@FakeBackend.durationMillis = durationMillis
                Snapshot.sendApplyNotifications()
            }
            // 让 state holder 里的 snapshotFlow 收集者先跑完
            delay(40)
        }

        suspend fun awaitOpens(count: Int, timeoutMillis: Long = 10_000): List<Opened> {
            eventually("等待第 $count 次打开，目前 ${opens.size} 次", timeoutMillis) { opens.size >= count }
            return opens.toList()
        }

        override suspend fun open(
            target: PlaybackTarget,
            startMillis: Long,
            playWhenReady: Boolean,
            subtitles: List<ExternalSubtitle>,
        ) {
            opens += Opened(target, startMillis, subtitles)
            positionMillis = 0L
            if (simulateNativeGenerations) {
                playbackGeneration += 1L
                bufferSnapshot = io.github.nihildigit.pikpak.PlaybackBufferSnapshot(
                    generation = playbackGeneration,
                    bufferedDuration = null,
                    sampledAt = kotlin.time.TimeSource.Monotonic.markNow(),
                )
                Snapshot.sendApplyNotifications()
            }
            onOpen()
        }

        override fun stop() {
            check(Thread.currentThread().name.startsWith("player-state")) {
                "PlaybackBackend.stop() must be invoked on the main state thread, was ${Thread.currentThread().name}"
            }
            if (zeroDurationOnStop) {
                durationMillis = 0L
                positionMillis = 0L
            }
            if (clearTracksOnStop) {
                subtitleTracks = emptyList()
                selectedSubtitleTrackId = null
            }
            stopCalls += 1
        }
        override suspend fun beginStop() = withContext(stateThread) {
            stop()
        }
        override suspend fun stopAndAwaitIdle() {
            withContext(stateThread) { stop() }
            onStopDrain()
        }
        override fun play() {
            isPlaying = true
        }
        override fun pause() {
            isPlaying = false
        }
        override fun seekTo(positionMillis: Long) {
            this.positionMillis = positionMillis
            if (simulateNativeGenerations) {
                playbackGeneration += 1L
                isBuffering = true
                bufferSnapshot = io.github.nihildigit.pikpak.PlaybackBufferSnapshot(
                    generation = playbackGeneration,
                    bufferedDuration = null,
                    sampledAt = kotlin.time.TimeSource.Monotonic.markNow(),
                )
            }
        }
        override fun setSpeed(speed: Float) = Unit
        override fun setAspectRatio(mode: PlayerAspectRatio) = Unit
        override fun setVolume(volume: Float) = Unit
    }
}
