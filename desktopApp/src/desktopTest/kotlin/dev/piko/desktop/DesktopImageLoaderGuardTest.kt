package dev.piko.desktop

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import dev.piko.ui.image.hasMediaContainerMagic
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath

class DesktopImageLoaderGuardTest {
    // Valid 1x1 transparent PNG
    private val oneByOnePngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    private fun testImageLoader(): ImageLoader =
        ImageLoader.Builder(PlatformContext.INSTANCE)
            .components { add(createDesktopLocalImageGuardInterceptor()) }
            .build()

    @Test
    fun rejectsLocalMediaFilesAndOversizedSparseFilesWithoutReadingIntoHeapWhileAllowingValidPng(): Unit = runBlocking {
        val dir = Files.createTempDirectory("piko-coil-guard").toFile()
        val loader = testImageLoader()
        try {
            // (a) Local .mp4 file passed via File, Path, okio.Path, file: URI, and raw path string
            val mp4File = File(dir, "sample.mp4").apply {
                writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()))
            }
            for (model in listOf<Any>(
                mp4File,
                mp4File.toPath(),
                mp4File.toOkioPath(),
                mp4File.toURI(),
                mp4File.toURI().toString(),
                mp4File.absolutePath,
            )) {
                val result = loader.execute(ImageRequest.Builder(PlatformContext.INSTANCE).data(model).build())
                assertIs<ErrorResult>(result, "Expected ErrorResult for local .mp4 model ${model::class.simpleName}")
            }

            // (b) Sparse file > 64 MiB (128 MiB) disguised with .png extension: must fail immediately via metadata check
            val hugeFile = File(dir, "huge-128m.png")
            RandomAccessFile(hugeFile, "rw").use { raf ->
                raf.setLength(128L * 1024L * 1024L)
            }
            val hugeResult = loader.execute(ImageRequest.Builder(PlatformContext.INSTANCE).data(hugeFile).build())
            assertIs<ErrorResult>(hugeResult, "Expected ErrorResult for >64 MiB local file")
            assertTrue(
                hugeResult.throwable.message?.contains("exceeds maximum size") == true,
                "Unexpected error for oversized file: ${hugeResult.throwable}",
            )

            // (c) Misnamed .png containing MP4 ftyp header or MKV EBML header: blocked by magic probe
            val disguisedMp4 = File(dir, "disguised.png").apply {
                writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte()))
            }
            val disguisedResult = loader.execute(ImageRequest.Builder(PlatformContext.INSTANCE).data(disguisedMp4).build())
            assertIs<ErrorResult>(disguisedResult, "Expected ErrorResult for disguised MP4 container")

            // (d) Valid small .png decodes cleanly into SuccessResult
            val validPng = File(dir, "valid.png").apply { writeBytes(oneByOnePngBytes) }
            val success = loader.execute(ImageRequest.Builder(PlatformContext.INSTANCE).data(validPng).build())
            assertIs<SuccessResult>(success, "Expected valid local PNG to decode cleanly")
        } finally {
            loader.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun magicHeaderGuardDistinguishesMediaContainersFromImageFormats() {
        // Media containers must be flagged
        assertTrue(hasMediaContainerMagic(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))) // MKV/WebM
        assertTrue(hasMediaContainerMagic("RIFF\u0000\u0000\u0000\u0000AVI ".encodeToByteArray())) // AVI
        assertTrue(hasMediaContainerMagic("RIFF\u0000\u0000\u0000\u0000WAVE".encodeToByteArray())) // WAV
        assertTrue(hasMediaContainerMagic("\u0000\u0000\u0000\u0018ftypisom".encodeToByteArray())) // MP4
        assertTrue(hasMediaContainerMagic("FLV\u0001\u0005".encodeToByteArray())) // FLV
        assertTrue(hasMediaContainerMagic("fLaC\u0000".encodeToByteArray())) // FLAC
        assertTrue(hasMediaContainerMagic("OggS\u0000".encodeToByteArray())) // Ogg
        assertTrue(hasMediaContainerMagic("ID3\u0003\u0000".encodeToByteArray())) // MP3

        // Valid image formats must NOT be flagged
        assertFalse(hasMediaContainerMagic(oneByOnePngBytes)) // PNG
        assertFalse(hasMediaContainerMagic("RIFF\u0000\u0000\u0000\u0000WEBP".encodeToByteArray())) // WebP
        assertFalse(hasMediaContainerMagic("\u0000\u0000\u0000\u0018ftypheic".encodeToByteArray())) // HEIC
        assertFalse(hasMediaContainerMagic("\u0000\u0000\u0000\u0018ftypavif".encodeToByteArray())) // AVIF
        assertFalse(hasMediaContainerMagic("\u0000\u0000\u0000\u0018ftypmif1".encodeToByteArray())) // HEIF mif1
    }
}
