package dev.piko.ui.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosVlcPolicyTest {
    @Test fun legacyExtensions() {
        for (name in listOf("a.MKV", "a.webm", "a.avi", "a.wmv", "a.flv", "a.rm", "a.rmvb", "a.vob")) {
            assertTrue(prefersIosVlc(name), name)
        }
    }

    @Test fun nativeExtensions() {
        for (name in listOf("a.mp4", "a.mov", "a.m4v", "a.ts", "a.m2ts", "a.mkv.mp4", "unknown")) {
            assertFalse(prefersIosVlc(name), name)
        }
    }

    @Test fun fallbackOnlyOnFormatFailures() {
        assertTrue(isIosVlcFallbackError("AVFoundationErrorDomain", -11833))
        assertTrue(isIosVlcFallbackError("AVFoundationErrorDomain", -11828))
        assertFalse(isIosVlcFallbackError("NSURLErrorDomain", -1009))
        assertFalse(isIosVlcFallbackError("AVFoundationErrorDomain", -11800))
        assertFalse(isIosVlcFallbackError(null, -11833))
    }

    @Test fun pausedSeekWaitsForClockAndOnlyIssuesOnce() {
        val request = IosVlcSeek(7_000, pausedAtMs = 2_000)
        val calls = mutableListOf<Long>()
        fun poll(ms: Long, position: Long, playing: Boolean = true) =
            request.advance(ms, position, 12_000, playing, true) { calls.add(it) }
        assertFalse(poll(0, 2_000, false))
        assertFalse(poll(200, 2_000))
        assertTrue(calls.isEmpty())
        assertFalse(poll(400, 2_200))
        assertFalse(poll(600, 2_400))
        assertTrue(poll(800, 7_100))
        assertEquals(listOf(7_000L), calls)
    }

    @Test fun playbackCanStartWithoutSeekSupport() {
        val request = IosVlcSeek(90_000)
        fun poll(ms: Long, pos: Long) =
            request.advance(ms, pos, 0, true, false) { error("cannot seek") }
        assertFalse(poll(3_000, 0))
        assertFalse(poll(4_000, 100))
        assertFalse(poll(5_999, 2_099))
        assertTrue(poll(6_000, 2_100))
    }

    @Test fun lateSeekSupportAndShorterReplacementFile() {
        val request = IosVlcSeek(90_000)
        assertFalse(request.advance(0, 100, 0, true, false) { error("not seekable yet") })
        assertFalse(request.advance(500, 600, 12_000, true, true) {
            assertEquals(11_999L, it)
            true
        })
        assertTrue(request.advance(700, 11_800, 12_000, true, true) { error("duplicate seek") })
    }

    @Test fun seekToZeroAndRejectedSeekAreBounded() {
        val request = IosVlcSeek(0, pausedAtMs = 4_000)
        var calls = 0
        fun poll(ms: Long) = request.advance(ms, 4_000, 10_000, true, true) {
            calls++
            assertEquals(0L, it)
            false
        }
        assertFalse(poll(0))
        assertFalse(poll(800))
        assertTrue(poll(2_000))
        assertEquals(2, calls)
    }
}
