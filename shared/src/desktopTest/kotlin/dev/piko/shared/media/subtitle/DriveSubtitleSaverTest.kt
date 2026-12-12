package dev.piko.shared.media.subtitle

import dev.piko.shared.data.DriveChange
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.TaskPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DriveSubtitleSaverTest {
    private class FakeSaveGateway(
        initialChildren: List<FileStat> = emptyList(),
        var failTrash: Boolean = false,
        var failRename: Boolean = false,
    ) : DriveSubtitleSaveGateway {
        val children = initialChildren.toMutableList()
        val operations = ArrayList<String>()
        val publishedChanges = ArrayList<DriveChange>()
        private var idSeq = 1

        override suspend fun presentRealChildren(parentId: String): Result<List<FileStat>> {
            operations += "presentRealChildren:$parentId"
            return Result.success(children.filter { !it.trashed && !it.isFolder && it.phase == TaskPhase.COMPLETE })
        }

        override suspend fun uploadBytes(parentId: String, name: String, bytes: ByteArray): Result<String> {
            operations += "upload:$name"
            val newId = "new_${idSeq++}"
            children += FileStat(
                kind = FileKind.FILE,
                id = newId,
                parentId = parentId,
                name = name,
                size = bytes.size.toString(),
                phase = TaskPhase.COMPLETE,
            )
            return Result.success(newId)
        }

        override suspend fun trash(ids: List<String>): Result<Unit> {
            operations += "trash:${ids.joinToString(",")}"
            if (failTrash) return Result.failure(IllegalStateException("trash failed"))
            children.removeAll { it.id in ids }
            return Result.success(Unit)
        }

        override suspend fun rename(fileId: String, name: String): Result<Unit> {
            operations += "rename:$fileId:$name"
            if (failRename) return Result.failure(IllegalStateException("rename failed"))
            val idx = children.indexOfFirst { it.id == fileId }
            if (idx >= 0) {
                children[idx] = children[idx].copy(name = name)
            }
            return Result.success(Unit)
        }

        override fun publish(change: DriveChange) {
            publishedChanges += change
        }
    }

    private fun dummySaver(): DriveSubtitleSaver = DriveSubtitleSaver(
        gatewayProvider = { _: PikPakClient -> error("unused") },
    )

    @Test
    fun `naming rules match stem convention and dot-number suffix without parentheses`() {
        assertEquals(
            "Movie.2024.chs.srt",
            DriveSubtitleSaver.suggestedFileName("Movie.2024.mkv", SubtitleOrigin.Online, "sub_123.srt", "chs", SubtitleFormat.SRT),
        )
        assertEquals(
            "Movie.2024.srt",
            DriveSubtitleSaver.suggestedFileName("Movie.2024.mkv", SubtitleOrigin.Online, "sub_123.srt", null, SubtitleFormat.SRT),
        )
        assertEquals(
            "Movie.2024.简日双语.ass",
            DriveSubtitleSaver.suggestedFileName("Movie.2024.mkv", SubtitleOrigin.Drive("f1"), "Movie.2024.简日双语.ass", "chs", SubtitleFormat.ASS),
        )
        assertEquals(
            "Movie.chs.3.srt",
            DriveSubtitleSaver.nextAvailableFileName(
                "Movie.chs.srt",
                setOf("Movie.chs.srt", "Movie.chs.2.srt"),
            ),
        )
    }

    @Test
    fun `replace conflict uploads temp with video stem prefix before trashing old then renames`() = runBlocking {
        val oldFile = FileStat(
            kind = FileKind.FILE,
            id = "old_sub",
            parentId = "dir1",
            name = "Movie.2024.chs.srt",
            phase = TaskPhase.COMPLETE,
        )
        val gateway = FakeSaveGateway(initialChildren = listOf(oldFile))
        val saver = dummySaver()

        val result = saver.save(
            gateway = gateway,
            videoFileId = "vid1",
            videoFileName = "Movie.2024.mkv",
            parentId = "dir1",
            desiredFileName = "Movie.2024.chs.srt",
            bakedBytes = "1\n00:00:01,000 --> 00:00:02,000\nHi\n".encodeToByteArray(),
            conflictStrategy = SaveConflictStrategy.ReplaceExisting,
            tempRandomSuffix = "999111",
        )

        val saved = assertIs<DriveSubtitleSaveResult.Saved>(result)
        assertEquals("new_1", saved.newFileId)
        assertEquals("Movie.2024.chs.srt", saved.fileName)
        assertEquals("old_sub", saved.replacedOldFileId)
        assertEquals(
            listOf(
                "presentRealChildren:dir1",
                "upload:Movie.2024.chs.piko-tmp-999111.srt",
                "trash:old_sub",
                "rename:new_1:Movie.2024.chs.srt",
            ),
            gateway.operations,
        )
        assertTrue(gateway.publishedChanges.any { it is DriveChange.Created })
        assertTrue(gateway.publishedChanges.any { it is DriveChange.Trashed })
        assertTrue(gateway.publishedChanges.any { it is DriveChange.Renamed })
    }

    @Test
    fun `trash failure preserves both files and rename failure keeps temp file without deleting`() = runBlocking {
        val oldFile = FileStat(
            kind = FileKind.FILE,
            id = "old_sub",
            parentId = "dir1",
            name = "Movie.chs.srt",
            phase = TaskPhase.COMPLETE,
        )
        val saver = dummySaver()

        val gwTrashFail = FakeSaveGateway(initialChildren = listOf(oldFile), failTrash = true)
        val trashFailResult = saver.save(
            gateway = gwTrashFail,
            videoFileId = "vid1",
            videoFileName = "Movie.mkv",
            parentId = "dir1",
            desiredFileName = "Movie.chs.srt",
            bakedBytes = "bytes".encodeToByteArray(),
            conflictStrategy = SaveConflictStrategy.ReplaceExisting,
            tempRandomSuffix = "111222",
        )
        val trashedErr = assertIs<DriveSubtitleSaveResult.SavedAsTempTrashFailed>(trashFailResult)
        assertTrue(trashedErr.tempFileName.startsWith("Movie.chs.piko-tmp-"))
        assertEquals(2, gwTrashFail.children.size)

        val gwRenameFail = FakeSaveGateway(initialChildren = listOf(oldFile), failRename = true)
        val renameFailResult = saver.save(
            gateway = gwRenameFail,
            videoFileId = "vid1",
            videoFileName = "Movie.mkv",
            parentId = "dir1",
            desiredFileName = "Movie.chs.srt",
            bakedBytes = "bytes".encodeToByteArray(),
            conflictStrategy = SaveConflictStrategy.ReplaceExisting,
            tempRandomSuffix = "333444",
        )
        val renameErr = assertIs<DriveSubtitleSaveResult.SavedAsTempRenameFailed>(renameFailResult)
        assertEquals(1, gwRenameFail.children.size)
        assertEquals(renameErr.newFileId, gwRenameFail.children.single().id)
    }

    @Test
    fun `saveAsNew on conflict picks dot-2 suffix and leaves existing untouched`() = runBlocking {
        val existing = FileStat(
            kind = FileKind.FILE,
            id = "existing_1",
            parentId = "dir1",
            name = "Movie.chs.srt",
            phase = TaskPhase.COMPLETE,
        )
        val gateway = FakeSaveGateway(initialChildren = listOf(existing))
        val saver = dummySaver()

        val result = saver.save(
            gateway = gateway,
            videoFileId = "vid1",
            videoFileName = "Movie.mkv",
            parentId = "dir1",
            desiredFileName = "Movie.chs.srt",
            bakedBytes = "bytes".encodeToByteArray(),
            conflictStrategy = SaveConflictStrategy.SaveAsNew,
        )
        val saved = assertIs<DriveSubtitleSaveResult.Saved>(result)
        assertEquals("Movie.chs.2.srt", saved.fileName)
        assertEquals(2, gateway.children.size)
    }
}
