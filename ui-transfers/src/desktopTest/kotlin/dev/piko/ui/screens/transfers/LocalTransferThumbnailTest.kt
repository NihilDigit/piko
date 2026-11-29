package dev.piko.ui.screens.transfers

import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import dev.piko.ui.platform.LocalFileActions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalTransferThumbnailTest {
    private class RecordingLocalFileActions : LocalFileActions {
        val requestedPaths = mutableListOf<String>()

        override fun thumbnailModel(path: String): Any? {
            requestedPaths += path
            return "local-model:$path"
        }

        override fun exists(path: String): Boolean = true
        override fun openExternally(path: String, isMedia: Boolean) = Unit
        override fun openContainingFolder(path: String) = Unit
        override val canShare: Boolean = false
        override fun share(path: String, isMedia: Boolean) = Unit
    }

    private fun downloadTask(
        fileName: String,
        status: DownloadStatus = DownloadStatus.COMPLETED,
        thumbnailLink: String = "",
        destinationPath: String = "/downloads/$fileName",
    ) = DownloadTask(
        taskId = "task-$fileName",
        fileId = "file-$fileName",
        fileName = fileName,
        gcid = "GCID",
        totalBytes = 4L * 1024L * 1024L * 1024L,
        downloadedBytes = if (status == DownloadStatus.COMPLETED) 4L * 1024L * 1024L * 1024L else 1024L,
        status = status,
        thumbnailLink = thumbnailLink,
        destinationPath = destinationPath,
    )

    @Test
    fun completedMediaWithoutRemoteThumbnailNeverFallsBackToLocalFile() {
        val files = RecordingLocalFileActions()
        for (name in listOf("movie.mp4", "episode.MKV", "track.mp3", "clip.mov", "archive.zip")) {
            assertFalse(hasLocalImageThumbnailExtension(name), "Media/non-image $name must not pass local image check")
            val model = resolveLocalTransferThumbnailModel(downloadTask(name), files)
            assertNull(model, "Completed $name without remote thumbnailLink must not pass local file to Coil")
        }
        assertTrue(files.requestedPaths.isEmpty(), "LocalFileActions.thumbnailModel must not be invoked for media files")
    }

    @Test
    fun completedVideoPreservesRemoteThumbnailLink() {
        val files = RecordingLocalFileActions()
        val remoteUrl = "https://cdn.example.com/thumb.jpg"
        val model = resolveLocalTransferThumbnailModel(
            downloadTask("movie.mp4", thumbnailLink = remoteUrl),
            files,
        )
        assertEquals(remoteUrl, model)
        assertTrue(files.requestedPaths.isEmpty())
    }

    @Test
    fun completedImagesFallBackToLocalThumbnailWhileIncompleteImagesDoNot() {
        val files = RecordingLocalFileActions()
        for (name in listOf("photo.jpg", "banner.PNG", "anim.webp", "shot.heic", "pic.avif")) {
            assertTrue(hasLocalImageThumbnailExtension(name), "Image $name should allow local thumbnail")
            val model = resolveLocalTransferThumbnailModel(downloadTask(name), files)
            assertEquals("local-model:/downloads/$name", model)
        }
        val beforeIncomplete = files.requestedPaths.size
        assertNull(
            resolveLocalTransferThumbnailModel(
                downloadTask("partial.png", status = DownloadStatus.DOWNLOADING),
                files,
            ),
        )
        assertNull(
            resolveLocalTransferThumbnailModel(
                downloadTask("paused.jpg", status = DownloadStatus.PAUSED),
                files,
            ),
        )
        assertEquals(beforeIncomplete, files.requestedPaths.size)
    }

    @Test
    fun uploadThumbnailOnlyUsesLocalFileForImagesNotVideos() {
        val files = RecordingLocalFileActions()
        assertNull(resolveLocalUploadThumbnailModel("huge-4k-video.mp4", "/videos/huge-4k-video.mp4", files))
        assertNull(resolveLocalUploadThumbnailModel("concert.mkv", "/videos/concert.mkv", files))
        assertNull(resolveLocalUploadThumbnailModel("audio.flac", "/music/audio.flac", files))
        assertTrue(files.requestedPaths.isEmpty())

        assertEquals(
            "local-model:/photos/cover.png",
            resolveLocalUploadThumbnailModel("cover.png", "/photos/cover.png", files),
        )
        assertEquals(
            "local-model:/photos/poster.JPEG",
            resolveLocalUploadThumbnailModel("poster.JPEG", "/photos/poster.JPEG", files),
        )
        assertEquals(listOf("/photos/cover.png", "/photos/poster.JPEG"), files.requestedPaths)
    }
}
