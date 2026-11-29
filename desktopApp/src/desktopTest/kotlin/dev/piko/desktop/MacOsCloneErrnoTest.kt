package dev.piko.desktop

import dev.piko.shared.media.cache.FileCloneOutcome
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MacOsCloneErrnoTest {
    @Test
    fun mapsSuccessAndUnsupportedErrnos() {
        assertEquals(FileCloneOutcome.Cloned, MacOs.mapCloneErrno(0))
        for (errno in listOf(18, 22, 45, 102)) {
            assertEquals(
                FileCloneOutcome.Unsupported,
                MacOs.mapCloneErrno(errno),
                "Expected Unsupported for Darwin errno=$errno",
            )
        }
    }

    @Test
    fun throwsIOExceptionForFatalStorageErrnos() {
        for (errno in listOf(5, 13, 28, 69)) {
            val error = assertFailsWith<IOException>("Expected IOException for Darwin errno=$errno") {
                MacOs.mapCloneErrno(errno)
            }
            assertTrue(error.message?.contains("errno=$errno") == true, "Unexpected message: ${error.message}")
        }
    }
}
