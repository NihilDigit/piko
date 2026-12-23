package dev.piko.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.FrameLimiter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxGlRecoveryTest {

    @Test
    fun clampLinuxFrameMillisProtectsAgainstZeroHzAndInvalidValues() {
        assertEquals(16L, clampLinuxFrameMillis(Long.MAX_VALUE))
        assertEquals(16L, clampLinuxFrameMillis(0L))
        assertEquals(16L, clampLinuxFrameMillis(-10L))
        assertEquals(16L, clampLinuxFrameMillis(1000L))
        assertEquals(1L, clampLinuxFrameMillis(1L))
        assertEquals(7L, clampLinuxFrameMillis(7L))
        assertEquals(16L, clampLinuxFrameMillis(16L))
        assertEquals(250L, clampLinuxFrameMillis(250L))
    }

    @Test
    fun installFrameMillisGuardPreventsSkiko1237DeadlockAndPreservesDelegate() = runBlocking {
        val scope = CoroutineScope(Job())
        var delegateCalls = 0
        var simulatedInterval = Long.MAX_VALUE
        val limiter = FrameLimiter(
            coroutineScope = scope,
            frameMillis = {
                delegateCalls++
                simulatedInterval
            },
        )
        try {
            val clampedRecords = mutableListOf<Pair<Long, Long>>()
            assertTrue(
                LinuxGlRecovery.installFrameMillisGuard(limiter) { raw, clamped ->
                    clampedRecords += raw to clamped
                },
            )
            // 幂等校验：重复安装不二次套娃
            assertTrue(LinuxGlRecovery.installFrameMillisGuard(limiter))

            // FrameLimiter 先发首帧再执行 preciseDelay(frameMillis())；连等两帧才能真正穿过 preciseDelay，
            // 若未钳制 0.0 Hz -> Long.MAX_VALUE，第二次 awaitNextFrame 会在此永久挂起触发超时
            withTimeout(1_000L) {
                limiter.awaitNextFrame()
                limiter.awaitNextFrame()
            }
            assertTrue(delegateCalls >= 1)
            assertTrue(clampedRecords.any { it.first == Long.MAX_VALUE && it.second == 16L })

            // 模拟显示器唤醒后恢复 120Hz（8ms），确认仍正常走原 lambda 返回值且不再触发钳制
            simulatedInterval = 8L
            withTimeout(1_000L) {
                limiter.awaitNextFrame()
            }
            val beforeCount = clampedRecords.size
            withTimeout(1_000L) {
                limiter.awaitNextFrame()
            }
            assertEquals(beforeCount, clampedRecords.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun suspendClockDetectorIdentifiesWallClockJumpOnly() {
        val detector = SuspendClockDetector(thresholdMs = 10_000L)
        assertFalse(detector.sample(wallMs = 1_000_000L, monoNanos = 10_000_000_000L))
        // 正常推进 5 秒：墙钟与单调时钟同步
        assertFalse(detector.sample(wallMs = 1_005_000L, monoNanos = 15_000_000_000L))
        // NTP 往回校时：不误判为休眠
        assertFalse(detector.sample(wallMs = 990_000L, monoNanos = 20_000_000_000L))
        // 系统休眠 60 秒后唤醒：墙钟前进 65 秒，单调时钟前进 5 秒
        assertTrue(detector.sample(wallMs = 1_055_000L, monoNanos = 25_000_000_000L))
        // 唤醒后恢复正常推进
        assertFalse(detector.sample(wallMs = 1_060_000L, monoNanos = 30_000_000_000L))
    }

    @Test
    fun recoveryTriggerStateCoversDeiconifyLongIdleAndSuspend() {
        val state = LinuxRecoveryTriggerState(idleFocusThresholdMs = 10_000L)

        // 短暂失焦（Alt-Tab）不触发恢复
        assertNull(state.onFocusChanged(focused = false, nowMs = 1_000L))
        assertNull(state.onFocusChanged(focused = true, nowMs = 5_000L))

        // 长静置（> 10s，如切工作区/锁屏）后重获焦点触发恢复，不驱逐缓存
        assertNull(state.onFocusChanged(focused = false, nowMs = 10_000L))
        val afterIdle = state.onFocusChanged(focused = true, nowMs = 25_000L)
        assertNotNull(afterIdle)
        assertFalse(afterIdle.purgeGpuCache)
        assertEquals("focus-after-idle", afterIdle.reason)

        // 最小化期间发生系统休眠，先挂起驱逐标记，待取消最小化时一并执行
        assertNull(state.onMinimizedChanged(isMinimized = true, nowMs = 30_000L))
        assertNull(state.onSuspendDetected())
        val afterDeiconify = state.onMinimizedChanged(isMinimized = false, nowMs = 90_000L)
        assertNotNull(afterDeiconify)
        assertTrue(afterDeiconify.purgeGpuCache)
        assertEquals("deiconified", afterDeiconify.reason)

        // 窗口可见状态下发生休眠唤醒，立即触发驱逐
        val immediateSuspend = state.onSuspendDetected()
        assertNotNull(immediateSuspend)
        assertTrue(immediateSuspend.purgeGpuCache)
        assertEquals("suspend-resume", immediateSuspend.reason)
    }
}
