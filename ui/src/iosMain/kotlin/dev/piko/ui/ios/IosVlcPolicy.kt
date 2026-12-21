package dev.piko.ui.ios

import kotlin.math.abs

internal fun prefersIosVlc(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in
        setOf("mkv", "webm", "avi", "wmv", "flv", "rm", "rmvb", "vob")

// AVFoundation format/decoder failures, not authentication, network or general I/O failures.
internal fun isIosVlcFallbackError(domain: String?, code: Long): Boolean =
    domain == "AVFoundationErrorDomain" && code in setOf(-11821L, -11828L, -11829L, -11833L)

/** Wait for a paused Matroska input to advance before issuing a seek. A stream
 * that can already play but never becomes seekable can still start at zero. */
internal class IosVlcSeek(
    private val targetMs: Long,
    private val pausedAtMs: Long? = null,
) {
    private var issued: Long? = null
    private var playableSince: Long? = null

    fun advance(
        elapsedMs: Long,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
        seekable: Boolean,
        seek: (Long) -> Boolean,
    ): Boolean {
        issued?.let { return abs(positionMs - it) <= 1_250L }
        if (!playing || positionMs <= 0L) return false
        val since = playableSince ?: elapsedMs.also { playableSince = it }
        if (pausedAtMs != null && abs(positionMs - pausedAtMs) < 100L && elapsedMs - since < 800L) return false
        val target = if (durationMs > 0L) targetMs.coerceAtMost(durationMs - 1L) else targetMs
        if (seekable && seek(target)) {
            issued = target
            return false
        }
        return elapsedMs - since >= 2_000L
    }
}
