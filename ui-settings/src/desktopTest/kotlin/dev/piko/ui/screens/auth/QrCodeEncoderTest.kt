package dev.piko.ui.screens.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QrCodeEncoderTest {

    @Test
    fun encodesPikPakQrLoginUrlAtExpectedVersionWithValidStructure() {
        val url = "https://mypikpak.com/drive/qr-login" +
            "?client_id=YNxT9w7GMdWvEOKa&scope=user%20pan%20offline&user_code=ABCD-EFGH&platform=Piko"
        val matrix = QrCodeMatrix.encode(url)
        // 124 bytes exceeds V7 (122 bytes) and selects Version 8 (ECC Level M capacity = 152 bytes), size = 49x49
        assertEquals(8, matrix.version)
        assertEquals(49, matrix.size)

        // Verify all three 7x7 finder patterns + 1-module separators
        fun assertFinder(ox: Int, oy: Int) {
            for (dy in 0..6) {
                for (dx in 0..6) {
                    val dist = maxOf(kotlin.math.abs(dx - 3), kotlin.math.abs(dy - 3))
                    val expectedDark = dist != 2
                    assertEquals(expectedDark, matrix[ox + dx, oy + dy], "finder mismatch at (${ox + dx},${oy + dy})")
                }
            }
        }
        assertFinder(0, 0)
        assertFinder(matrix.size - 7, 0)
        assertFinder(0, matrix.size - 7)

        // Timing patterns along row 6 and col 6 between separators
        for (i in 8 until matrix.size - 8) {
            assertEquals(i % 2 == 0, matrix[i, 6], "horizontal timing mismatch at $i")
            assertEquals(i % 2 == 0, matrix[6, i], "vertical timing mismatch at $i")
        }

        // Mandatory dark module at (8, size - 8)
        assertTrue(matrix[8, matrix.size - 8])
    }

    @Test
    fun encodesShortAndLongPayloadsAcrossVersionBoundaries() {
        val v1 = QrCodeMatrix.encode("hello")
        assertEquals(1, v1.version)
        assertEquals(21, v1.size)

        // 200 ASCII bytes requires Version 10 (16-bit byte length header)
        val longText = "https://mypikpak.com/drive/qr-login?" + "a".repeat(164)
        val v10 = QrCodeMatrix.encode(longText)
        assertEquals(10, v10.version)
        assertEquals(57, v10.size)
        // Top-left separator must stay light
        for (i in 0..7) {
            assertFalse(v10[7, i])
            assertFalse(v10[i, 7])
        }
    }
}
