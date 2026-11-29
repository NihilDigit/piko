package dev.piko.desktop

import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BundledNativesTest {
    @Test
    fun `useBundledSqlite points to canonical bundled sqliteJni library`() {
        val sqliteDirPath = System.getProperty("piko.test.sqlite")
        assertNotNull(sqliteDirPath, "Expected piko.test.sqlite to be provided by desktopTest")
        val sqliteDir = File(sqliteDirPath).canonicalFile
        val expectedName = System.mapLibraryName("sqliteJni")
        assertTrue(sqliteDir.resolve(expectedName).isFile, "Missing bundled $expectedName in $sqliteDir")

        val prevResources = System.getProperty("compose.application.resources.dir")
        val prevPath = System.getProperty("androidx.sqlite.driver.bundled.path")
        val prevName = System.getProperty("androidx.sqlite.driver.bundled.name")
        val tempDbDir = Files.createTempDirectory("piko-bundled-natives-test").toFile()
        try {
            System.setProperty("compose.application.resources.dir", sqliteDir.parentFile.absolutePath)
            useBundledSqlite()
            assertEquals(sqliteDir.absolutePath, System.getProperty("androidx.sqlite.driver.bundled.path"))
            assertEquals(expectedName, System.getProperty("androidx.sqlite.driver.bundled.name"))

            DesktopPikoTreeDatabaseFactory(tempDbDir).open("natives-smoke").use { db ->
                assertEquals("3.50.1", db.scalarString("SELECT sqlite_version()"))
            }
        } finally {
            tempDbDir.deleteRecursively()
            restoreProp("compose.application.resources.dir", prevResources)
            restoreProp("androidx.sqlite.driver.bundled.path", prevPath)
            restoreProp("androidx.sqlite.driver.bundled.name", prevName)
        }
    }

    @Test
    fun `macOS tryCloneFile returns ENOTSUP cleanly on non-macOS hosts`() {
        if (isMacOs) return
        val dir = Files.createTempDirectory("piko-clone-test").toFile()
        try {
            val src = dir.resolve("src.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val dst = dir.resolve("dst.bin")
            assertEquals(45, MacOs.tryCloneFile(src.absolutePath, dst.absolutePath))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun restoreProp(name: String, previous: String?) {
        if (previous == null) System.clearProperty(name) else System.setProperty(name, previous)
    }
}
