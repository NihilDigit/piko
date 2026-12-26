package dev.piko.desktop

import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import dev.piko.shared.data.LocalWriteException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopLocalFileAccessTest {
    @Test
    fun `computeCid and computeGcid distinguish identical and different same-size files`(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("piko-local-hash-test")
        val cacheDir = Files.createTempDirectory("piko-local-hash-cache")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
            val differentMiddle = payload.copyOf().also { it[40 * 1024] = (it[40 * 1024].toInt() xor 0x5A).toByte() }
            val a = rootDir.resolve("a.bin")
            val b = rootDir.resolve("b.bin")
            val c = rootDir.resolve("c.bin")
            Files.write(a, payload)
            Files.write(b, payload)
            Files.write(c, differentMiddle)

            val access = DesktopLocalFileAccess(scope, {}, cacheDir.toFile())
            val mount = LocalMount("m1", "acct", "parent", rootDir.toString(), "Root", 0L)
            val locA = LocalLocation("m1", listOf("a.bin"), directory = false)
            val locB = LocalLocation("m1", listOf("b.bin"), directory = false)
            val locC = LocalLocation("m1", listOf("c.bin"), directory = false)

            val cidA = access.computeCid(mount, locA, payload.size.toLong())
            val cidB = access.computeCid(mount, locB, payload.size.toLong())
            val cidC = access.computeCid(mount, locC, payload.size.toLong())
            assertNotNull(cidA)
            assertEquals(cidA, cidB)
            // 40 KiB offset sits outside XunleiCid's 3x20 KiB head/mid/tail windows, so CID matches...
            assertEquals(cidA, cidC)

            // ...while full GCID catches the difference!
            val gcidA = access.computeGcid(mount, locA, payload.size.toLong())
            val gcidB = access.computeGcid(mount, locB, payload.size.toLong())
            val gcidC = access.computeGcid(mount, locC, payload.size.toLong())
            assertNotNull(gcidA)
            assertEquals(gcidA, gcidB)
            assertNotEquals(gcidA, gcidC)
        } finally {
            scope.cancel()
            rootDir.toFile().deleteRecursively()
            cacheDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `createFolder rename and move enforce collisions and ancestor guards`(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("piko-local-write-test")
        val cacheDir = Files.createTempDirectory("piko-local-write-cache")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val access = DesktopLocalFileAccess(scope, {}, cacheDir.toFile())
            assertTrue(access.supportsWrite)
            val mount = LocalMount("m1", "acct", "parent", rootDir.toString(), "Root", 0L)

            val subA = access.createFolder(mount, mount.location, "FolderA")
            val subB = access.createFolder(mount, mount.location, "FolderB")
            assertTrue(Files.isDirectory(rootDir.resolve("FolderA")))
            assertFailsWith<LocalWriteException> { access.createFolder(mount, mount.location, "FolderA") }

            val filePath = rootDir.resolve("FolderA").resolve("clip.mkv")
            Files.writeString(filePath, "hello")
            val fileLoc = subA.child("clip.mkv", directory = false)

            val renamed = access.rename(mount, fileLoc, "renamed.mkv")
            assertEquals("renamed.mkv", renamed.segments.last())
            assertFalse(Files.exists(filePath))
            assertTrue(Files.exists(rootDir.resolve("FolderA").resolve("renamed.mkv")))

            val moved = access.move(mount, listOf(renamed), subB)
            assertEquals(listOf("FolderB", "renamed.mkv"), moved.single().segments)
            assertTrue(Files.exists(rootDir.resolve("FolderB").resolve("renamed.mkv")))
            assertFalse(Files.exists(rootDir.resolve("FolderA").resolve("renamed.mkv")))

            // Cannot move a folder into itself or its descendant.
            val nested = access.createFolder(mount, subB, "Nested")
            assertFailsWith<LocalWriteException> { access.move(mount, listOf(subB), nested) }

            // Trailing dot is rejected to prevent Windows silent stripping.
            assertFailsWith<LocalWriteException> { access.createFolder(mount, mount.location, "TrailingDot.") }

            // Windows reserved device names are rejected cleanly on Windows.
            if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
                assertFailsWith<LocalWriteException> { access.createFolder(mount, mount.location, "CON") }
                assertFailsWith<LocalWriteException> { access.createFolder(mount, mount.location, "nul.txt") }
            }

            // Hard link sibling must NOT be mistaken for a case-only rename.
            val hlOrig = rootDir.resolve("FolderB").resolve("hl-a.bin")
            val hlLink = rootDir.resolve("FolderB").resolve("hl-b.bin")
            Files.writeString(hlOrig, "hardlink-content")
            val createdHardLink = runCatching { Files.createLink(hlLink, hlOrig) }.isSuccess
            if (createdHardLink) {
                assertFailsWith<LocalWriteException> {
                    access.rename(mount, subB.child("hl-a.bin", false), "hl-b.bin")
                }
                assertTrue(Files.exists(hlOrig))
                assertTrue(Files.exists(hlLink))
            }

            // Case-only rename actually updates the on-disk filename on case-insensitive filesystems (NTFS/ReFS/APFS).
            val lowerPath = rootDir.resolve("FolderB").resolve("abc-123.mkv")
            Files.writeString(lowerPath, "case-test")
            val lowerLoc = subB.child("abc-123.mkv", directory = false)
            val upperLoc = access.rename(mount, lowerLoc, "ABC-123.mkv")
            assertEquals("ABC-123.mkv", upperLoc.segments.last())
            val actualNames = Files.list(rootDir.resolve("FolderB")).use { stream ->
                stream.map { it.fileName.toString() }.toList()
            }
            assertTrue("ABC-123.mkv" in actualNames, "Expected ABC-123.mkv on disk, found: $actualNames")
            assertFalse("abc-123.mkv" in actualNames)

            // Intra-batch name collision in move is rejected before touching disk.
            val subC = access.createFolder(mount, mount.location, "FolderC")
            Files.writeString(rootDir.resolve("FolderA").resolve("dup.mkv"), "fromA")
            Files.writeString(rootDir.resolve("FolderB").resolve("dup.mkv"), "fromB")
            assertFailsWith<LocalWriteException> {
                access.move(
                    mount,
                    listOf(subA.child("dup.mkv", false), subB.child("dup.mkv", false)),
                    subC,
                )
            }
            assertTrue(Files.exists(rootDir.resolve("FolderA").resolve("dup.mkv")))
            assertTrue(Files.exists(rootDir.resolve("FolderB").resolve("dup.mkv")))
        } finally {
            scope.cancel()
            rootDir.toFile().deleteRecursively()
            cacheDir.toFile().deleteRecursively()
        }
    }
}
