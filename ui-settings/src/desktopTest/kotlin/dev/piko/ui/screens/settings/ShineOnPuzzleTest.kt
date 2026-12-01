package dev.piko.ui.screens.settings

import dev.piko.ui.audio.wrapPcm16MonoAsWav
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ShineOnPuzzleTest {
    @Test
    fun sydsThemeOrderSolvesOnlyWhenPressedInCanonicalSequence() {
        var progress = 0

        // Pressing a non-starting note stays at 0
        val wrongStart = advancePuzzleProgress(progress, pressedNoteId = 1)
        assertFalse(wrongStart.matched)
        assertFalse(wrongStart.solved)
        assertEquals(0, wrongStart.nextProgress)

        // Match first two notes: B♭ (0) -> F (1)
        val step1 = advancePuzzleProgress(progress, pressedNoteId = 0)
        assertTrue(step1.matched)
        assertFalse(step1.solved)
        assertEquals(1, step1.nextProgress)
        progress = step1.nextProgress

        val step2 = advancePuzzleProgress(progress, pressedNoteId = 1)
        assertTrue(step2.matched)
        assertFalse(step2.solved)
        assertEquals(2, step2.nextProgress)
        progress = step2.nextProgress

        // Wrong note that matches B♭ (0) resets to 1
        val wrongRestart = advancePuzzleProgress(progress, pressedNoteId = 0)
        assertFalse(wrongRestart.matched)
        assertFalse(wrongRestart.solved)
        assertEquals(1, wrongRestart.nextProgress)

        // Wrong note that does not match B♭ (0) resets to 0
        val wrongReset = advancePuzzleProgress(progress, pressedNoteId = 3)
        assertFalse(wrongReset.matched)
        assertFalse(wrongReset.solved)
        assertEquals(0, wrongReset.nextProgress)

        // Complete all 4 in canonical Syd's Theme order: B♭ -> F -> G -> E (0 -> 1 -> 2 -> 3)
        progress = 0
        SYDS_THEME_TARGET_ORDER.forEachIndexed { index, noteId ->
            val outcome = advancePuzzleProgress(progress, pressedNoteId = noteId)
            assertTrue(outcome.matched)
            assertEquals(index + 1, outcome.nextProgress)
            assertEquals(index == SYDS_THEME_TARGET_ORDER.lastIndex, outcome.solved)
            progress = outcome.nextProgress
        }
    }

    @Test
    fun shuffledDisplayOrderIsValidPermutationAndNotTrivial() {
        val rng = Random(42)
        repeat(20) {
            val display = shuffledPuzzleDisplayOrder(rng)
            assertEquals(SYDS_THEME_TARGET_ORDER.toSet(), display.toSet())
            assertEquals(4, display.size)
            assertNotEquals(SYDS_THEME_TARGET_ORDER, display)
        }
    }

    @Test
    fun scoreTimestampsAreMonotonicAndCoverAllFourLyricLines() {
        assertTrue(SHINE_ON_SCORE.isNotEmpty())
        for (i in 1 until SHINE_ON_SCORE.size) {
            assertTrue(
                SHINE_ON_SCORE[i].timeMs >= SHINE_ON_SCORE[i - 1].timeMs,
                "Score note $i timestamp must be monotonic",
            )
        }
        val triggeredLines = SHINE_ON_SCORE.mapNotNull { it.lyricLineIndex }
        assertEquals(listOf(1, 2, 3, 4), triggeredLines)
    }

    @Test
    fun wrapPcm16MonoAsWavProducesValidRiffHeaderAndPayload() {
        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val wav = wrapPcm16MonoAsWav(pcm, sampleRate = 44100)
        assertEquals(48, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVE", wav.copyOfRange(8, 12).decodeToString())
        assertEquals("fmt ", wav.copyOfRange(12, 16).decodeToString())
        assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
        assertEquals(40, (wav[4].toInt() and 0xFF) or ((wav[5].toInt() and 0xFF) shl 8))
        assertEquals(4, (wav[40].toInt() and 0xFF) or ((wav[41].toInt() and 0xFF) shl 8))
        assertEquals(pcm.toList(), wav.copyOfRange(44, 48).toList())
    }
}
