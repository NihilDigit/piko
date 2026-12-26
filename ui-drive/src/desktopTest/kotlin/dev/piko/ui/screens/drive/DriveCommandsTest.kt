package dev.piko.ui.screens.drive

import dev.piko.shared.data.ArchiveEntryId
import dev.piko.shared.data.ImportPreviewLocation
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.VaultEntry
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriveCommandsTest {
    private fun inputs(place: CommandPlace, selecting: Boolean, nameParsing: Boolean = true, selectedVideoCount: Int = 0, feedSupported: Boolean = true) = CommandInputs(
        place = place,
        atRoot = place == CommandPlace.ROOT,
        selecting = selecting,
        clipboardFull = true,
        itemCount = 5,
        allSelected = false,
        typeCount = 3,
        filtering = false,
        feedSupported = feedSupported,
        selectedVideoCount = selectedVideoCount,
        nameParsing = nameParsing,
    )

    @Test
    fun `place commands only in a real folder and naming follows the parser switch`() {
        val realFolders = setOf(CommandPlace.ROOT, CommandPlace.FOLDER)
        val browsableFolders = setOf(CommandPlace.ROOT, CommandPlace.FOLDER, CommandPlace.VIRTUAL_FOLDER)
        for (place in CommandPlace.entries) {
            val on = driveCommands(inputs(place, selecting = false))
            assertEquals(place in realFolders, on.findDuplicates, "$place")
            assertEquals(place in browsableFolders, on.canonicalNaming, "$place")
            assertEquals(false, driveCommands(inputs(place, selecting = false, nameParsing = false)).canonicalNaming, "$place")
        }
    }

    @Test
    fun `selection swaps create for select all and needs videos for feed`() {
        for (place in CommandPlace.entries) {
            val idle = driveCommands(inputs(place, selecting = false))
            val selecting = driveCommands(inputs(place, selecting = true))
            assertEquals(false, idle.selectAll, "$place")
            assertEquals(idle.copy(create = false, selectAll = selecting.selectAll, gallery = false, feed = false), selecting, "$place")
        }
    }

    @Test
    fun `selected videos open a fixed feed from browsable places`() {
        val nonFeedPlaces = setOf(CommandPlace.TRASH, CommandPlace.ARCHIVE, CommandPlace.IMPORT_PREVIEW)
        for (place in CommandPlace.entries) {
            val selected = inputs(place, selecting = true, selectedVideoCount = 2)
            assertEquals(place !in nonFeedPlaces, driveCommands(selected).gallery, "$place")
            assertEquals(place !in nonFeedPlaces, driveCommands(selected).feed, "$place")
            assertEquals(false, driveCommands(inputs(place, selecting = true, selectedVideoCount = 2, feedSupported = false)).feed)
            assertEquals(false, driveCommands(inputs(place, selecting = true)).gallery)
            assertEquals(false, driveCommands(inputs(place, selecting = true)).feed)
        }
    }

    @Test
    fun `empty folders retain paste when the clipboard has files`() {
        for (place in CommandPlace.entries) {
            for (clipboardFull in listOf(false, true)) {
                val commands = driveCommands(CommandInputs(
                    place = place,
                    atRoot = place == CommandPlace.ROOT,
                    selecting = false,
                    clipboardFull = clipboardFull,
                    itemCount = 0,
                    allSelected = false,
                    typeCount = 0,
                    filtering = false,
                    feedSupported = false,
                    nameParsing = true,
                ))
                assertEquals(clipboardFull && place in setOf(CommandPlace.ROOT, CommandPlace.FOLDER, CommandPlace.VIRTUAL_FOLDER), commands.paste, "$place")
                assertEquals(false, commands.findDuplicates, "$place")
                assertEquals(false, commands.canonicalNaming, "$place")
                assertEquals(false, commands.emptyPlace, "$place")
            }
        }
    }

    @Test
    fun `viewSpaceMap is enabled only for a single real cloud folder`() {
        val cloudFolder = FileStat(kind = FileKind.FOLDER, id = "cloud-folder-1", name = "Movies")
        val cloudFile = FileStat(kind = FileKind.FILE, id = "cloud-file-1", name = "movie.mkv")
        val localFolder = FileStat(kind = FileKind.FOLDER, id = LocalLocation("mount-1").id, name = "Local")
        val archiveFolder = FileStat(kind = FileKind.FOLDER, id = ArchiveEntryId.of("arc", "", 0, "sub"), name = "Sub")
        val importFolder = FileStat(kind = FileKind.FOLDER, id = ImportPreviewLocation("root", "sub").id, name = "Preview")

        assertTrue(itemCommands(CommandPlace.ROOT, listOf(cloudFolder)).viewSpaceMap)
        assertTrue(itemCommands(CommandPlace.FOLDER, listOf(cloudFolder)).viewSpaceMap)
        assertTrue(itemCommands(CommandPlace.SEARCH, listOf(cloudFolder)).viewSpaceMap)
        assertTrue(itemCommands(CommandPlace.LIBRARY, listOf(cloudFolder)).viewSpaceMap)

        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(cloudFile)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(cloudFolder, cloudFile)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.TRASH, listOf(cloudFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.ARCHIVE, listOf(cloudFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.ARCHIVE, listOf(archiveFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.LOCAL, listOf(localFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(localFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.IMPORT_PREVIEW, listOf(importFolder)).viewSpaceMap)
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(importFolder)).viewSpaceMap)
    }

    @Test
    fun `mounted roots nested files and mixed selections never expose cloud writes while keeping read-only tools`() {
        val root = FileStat(id = LocalLocation("mount-1").id, kind = FileKind.FOLDER, name = "Local")
        val video = FileStat(id = LocalLocation("mount-1", listOf("movie.mkv"), false).id, name = "movie.mkv")
        val cloud = FileStat(id = "cloud", name = "cloud.mkv")
        for (place in listOf(CommandPlace.ROOT, CommandPlace.FOLDER, CommandPlace.LOCAL, CommandPlace.SEARCH)) {
            for (targets in listOf(listOf(root), listOf(video), listOf(root, cloud), listOf(video, cloud))) {
                val commands = itemCommands(place, targets)
                assertFalse(commands.cutCopy)
                assertFalse(commands.rename)
                assertFalse(commands.share)
                assertFalse(commands.moveToTrash)
                assertFalse(commands.restoreOrDelete)
                assertFalse(commands.moveCopyTo)
                assertFalse(commands.download)
                assertFalse(commands.downloadAtQuality)
                assertFalse(commands.extract)
                assertFalse(commands.removeRecord)
                assertFalse(commands.vault)
                assertFalse(commands.unvault)
            }
        }
        val local = driveCommands(CommandInputs(CommandPlace.LOCAL, false, false, true, 5, false, 2, false, true, true))
        assertFalse(local.create)
        assertFalse(local.paste)
        assertFalse(local.addLink)
        assertFalse(local.canonicalNaming)
        assertFalse(local.findDuplicates)
        assertTrue(local.sort)
        assertTrue(local.filter)
        assertTrue(local.gallery)
        assertTrue(local.feed)
    }

    @Test
    fun `fully vaulted selection hides archive only when every target is a full folder`() {
        val full = FileStat(kind = FileKind.FOLDER, id = "full", name = "full")
        val partial = FileStat(kind = FileKind.FOLDER, id = "partial", name = "partial")
        val file = FileStat(kind = FileKind.FILE, id = "file", name = "file")
        val fullIds = setOf(full.id)
        val vaultAllowed = setOf(CommandPlace.ROOT, CommandPlace.FOLDER, CommandPlace.SEARCH)
        val unvaultAllowed = setOf(CommandPlace.ROOT, CommandPlace.FOLDER, CommandPlace.VIRTUAL_FOLDER, CommandPlace.SEARCH)
        for (place in CommandPlace.entries) {
            assertFalse(itemCommands(place, listOf(full), fullIds).vault, "$place")
            assertEquals(place in unvaultAllowed, itemCommands(place, listOf(full), fullIds).unvault, "$place")
            assertEquals(place in vaultAllowed, itemCommands(place, listOf(full, partial), fullIds).vault, "$place")
            assertEquals(place in vaultAllowed, itemCommands(place, listOf(full, file), fullIds).vault, "$place")
        }
    }

    @Test
    fun `vaulted single multi-select and mixed selections enable rename move and cut while gating share and copy`() {
        val vaulted1 = VaultEntry.create("ABC-123.mkv", 1024, "GCID1", null, 0).toFileStat("folder-1")
        val vaulted2 = VaultEntry.create("DEF-456.mkv", 2048, "GCID2", null, 0).toFileStat("folder-1")
        val normal = FileStat(kind = FileKind.FILE, id = "real-1", parentId = "folder-1", name = "GHI-789.mkv")

        for (targets in listOf(listOf(vaulted1), listOf(vaulted1, vaulted2), listOf(vaulted1, normal))) {
            val cmds = itemCommands(CommandPlace.FOLDER, targets)
            assertTrue(cmds.rename, "Vaulted & mixed selections must allow rename")
            assertTrue(cmds.moveTo, "Vaulted & mixed selections must allow move")
            assertTrue(cmds.cut, "Vaulted & mixed selections must allow cut")
            assertTrue(cmds.moveToTrash, "Vaulted & mixed selections must allow remove/trash")
            assertFalse(cmds.share, "Vaulted entries cannot be shared directly")
            assertFalse(cmds.moveCopyTo, "Copy-to remains gated to real files")
            assertFalse(cmds.cutCopy, "Copy remains gated to real files")
        }

        val trashCmds = itemCommands(CommandPlace.TRASH, listOf(vaulted1, vaulted2))
        assertFalse(trashCmds.rename)
        assertFalse(trashCmds.moveTo)
        assertFalse(trashCmds.cut)
    }

    @Test
    fun `folder structure commands require real cloud folders in a real folder context`() {
        val folder1 = FileStat(kind = FileKind.FOLDER, id = "cloud-dir-1", name = "A")
        val folder2 = FileStat(kind = FileKind.FOLDER, id = "cloud-dir-2", name = "B")
        val file = FileStat(kind = FileKind.FILE, id = "cloud-file-1", name = "a.mkv")
        val localFolder = FileStat(kind = FileKind.FOLDER, id = LocalLocation("mount-1").id, name = "Local")

        val single = itemCommands(CommandPlace.FOLDER, listOf(folder1))
        assertTrue(single.unwrapOrFlatten)
        assertFalse(single.mergeFolders)

        val multi = itemCommands(CommandPlace.ROOT, listOf(folder1, folder2))
        assertTrue(multi.unwrapOrFlatten)
        assertTrue(multi.mergeFolders)

        // Mixed folder + file, search results, trash, archive, or local mounts must disable both.
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(folder1, file)).unwrapOrFlatten)
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(folder1, file)).mergeFolders)
        assertFalse(itemCommands(CommandPlace.SEARCH, listOf(folder1, folder2)).unwrapOrFlatten)
        assertFalse(itemCommands(CommandPlace.TRASH, listOf(folder1, folder2)).unwrapOrFlatten)
        assertFalse(itemCommands(CommandPlace.ARCHIVE, listOf(folder1, folder2)).unwrapOrFlatten)
        assertFalse(itemCommands(CommandPlace.FOLDER, listOf(localFolder)).unwrapOrFlatten)
    }

    @Test
    fun `virtual reference folders suppress physical-only actions while retaining rename move cut and unvault`() {
        val vFolder = FileStat(kind = FileKind.FOLDER, id = dev.piko.shared.data.VirtualVaultLocation.of("v1"), name = "Season 1")
        val cmds = itemCommands(CommandPlace.FOLDER, listOf(vFolder))
        assertTrue(cmds.rename)
        assertTrue(cmds.moveTo)
        assertTrue(cmds.cut)
        assertTrue(cmds.moveToTrash)
        assertTrue(cmds.unvault)
        assertTrue(cmds.download)
        assertFalse(cmds.share)
        assertFalse(cmds.cutCopy)
        assertFalse(cmds.moveCopyTo)
        assertFalse(cmds.vault)
        assertFalse(cmds.viewSpaceMap)
        assertFalse(cmds.unwrapOrFlatten)
        assertFalse(cmds.mergeFolders)
    }

    @Test
    fun `writable local mount enables local governance commands while protecting mount root`() {
        val root = FileStat(id = LocalLocation("mount-1").id, kind = FileKind.FOLDER, name = "Local")
        val subFolder = FileStat(id = LocalLocation("mount-1", listOf("Sub"), true).id, kind = FileKind.FOLDER, name = "Sub")
        val video = FileStat(id = LocalLocation("mount-1", listOf("movie.mkv"), false).id, name = "movie.mkv")

        val placeCmds = driveCommands(
            CommandInputs(
                place = CommandPlace.LOCAL,
                atRoot = false,
                selecting = false,
                clipboardFull = true,
                itemCount = 5,
                allSelected = false,
                typeCount = 2,
                filtering = false,
                feedSupported = true,
                nameParsing = true,
                localWritable = true,
            ),
        )
        assertTrue(placeCmds.create)
        assertTrue(placeCmds.paste)
        assertTrue(placeCmds.findDuplicates)
        assertTrue(placeCmds.canonicalNaming)
        assertFalse(placeCmds.addLink)

        // Non-root local items can be renamed, cut, and moved to system trash, but never shared/downloaded/vaulted.
        for (targets in listOf(listOf(video), listOf(subFolder), listOf(video, subFolder))) {
            val cmds = itemCommands(CommandPlace.LOCAL, targets, localWritable = true)
            assertTrue(cmds.rename)
            assertTrue(cmds.cut)
            assertTrue(cmds.moveToTrash)
            assertFalse(cmds.share)
            assertFalse(cmds.download)
            assertFalse(cmds.vault)
            assertFalse(cmds.cutCopy)
            assertFalse(cmds.viewSpaceMap)
        }

        // Mount root itself must remain protected even when localWritable = true.
        val rootCmds = itemCommands(CommandPlace.FOLDER, listOf(root), localWritable = true)
        assertFalse(rootCmds.rename)
        assertFalse(rootCmds.cut)
        assertFalse(rootCmds.moveToTrash)
    }
}
