package dev.piko.ui.image

import coil3.Uri
import coil3.filePath
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.toUri
import dev.piko.data.repository.isPlayableMedia
import dev.piko.shared.log.PikoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

const val MAX_LOCAL_IMAGE_BYTES: Long = 64L * 1024L * 1024L

private const val IMAGE_GUARD_TAG = "Image"
private const val HEADER_PROBE_BYTES = 16L

private val MEDIA_FTYP_BRANDS = setOf(
    "isom", "iso2", "iso3", "iso4", "iso5", "iso6",
    "mp41", "mp42", "mp71", "qt  ",
    "M4V ", "M4A ", "M4B ", "M4P ",
    "3gp4", "3gp5", "3gp6", "3gp7", "3g2a", "3g2b",
    "dash", "avc1", "f4v ", "MSNV",
    "NDAS", "NDSC", "NDSH", "NDSM", "NDSP", "NDSS", "NDXC", "NDXH", "NDXM", "NDXP", "NDXS",
)

/**
 * 拦截误传入 Coil Skia 解码器的超大本机文件或音视频容器文件：
 * Desktop 与 iOS 上的 `SkiaImageDecoder` 会将输入流完整读入单个 `ByteArray`，
 * 若任意入口将数百 MB 或数 GB 的本地视频/非图片文件交给 Coil，会直接触发 OOM 闪退。
 * 所有磁盘元数据与文件头探测均在 `Dispatchers.IO` 执行，不阻塞界面线程。
 */
class LocalImageGuardInterceptor(
    private val maxBytes: Long = MAX_LOCAL_IMAGE_BYTES,
    private val platformLocalPath: (Any) -> Path? = { null },
) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val localPath = resolveLocalPath(request.data) ?: return chain.proceed()
        val rejection = withContext(Dispatchers.IO) {
            inspectLocalFile(request.fileSystem, localPath)
        }
        if (rejection != null) {
            return ErrorResult(
                image = request.error(),
                request = request,
                throwable = rejection,
            )
        }
        return chain.proceed()
    }

    internal fun resolveLocalPath(data: Any): Path? {
        platformLocalPath(data)?.let { return it }
        return when (data) {
            is Path -> data
            is Uri -> {
                if (data.scheme == null || data.scheme.equals("file", ignoreCase = true)) {
                    data.filePath?.takeIf { it.isNotBlank() }?.toPath()
                } else {
                    null
                }
            }
            is String -> resolveLocalPathString(data)
            else -> null
        }
    }

    private fun inspectLocalFile(fileSystem: FileSystem, path: Path): Throwable? {
        val fileName = path.name
        val ext = safeExtension(fileName)
        if (fileName.isPlayableMedia()) {
            PikoLog.w(IMAGE_GUARD_TAG, "Blocked local media file from image loader: ext=$ext")
            return IllegalArgumentException("Unsupported local media file for image decoding")
        }
        val metadata = runCatching { fileSystem.metadataOrNull(path) }.getOrNull()
            ?: return IllegalStateException("Local image file does not exist")
        if (metadata.isDirectory || !metadata.isRegularFile) {
            PikoLog.w(IMAGE_GUARD_TAG, "Blocked non-regular local path from image loader: ext=$ext")
            return IllegalArgumentException("Local image path is not a regular file")
        }
        val size = metadata.size
        if (size != null && size > maxBytes) {
            PikoLog.w(IMAGE_GUARD_TAG, "Blocked oversized local image file: sizeBytes=$size, limitBytes=$maxBytes, ext=$ext")
            return IllegalArgumentException("Local image file exceeds maximum size ($size > $maxBytes bytes)")
        }
        val header = readHeaderBytes(fileSystem, path)
        if (header != null && hasMediaContainerMagic(header)) {
            PikoLog.w(IMAGE_GUARD_TAG, "Blocked local file with media container signature: sizeBytes=${size ?: -1}, ext=$ext")
            return IllegalArgumentException("Unsupported local media container for image decoding")
        }
        return null
    }
}

private fun resolveLocalPathString(raw: String): Path? {
    if (raw.isBlank()) return null
    if (raw.startsWith("http://", ignoreCase = true) ||
        raw.startsWith("https://", ignoreCase = true) ||
        raw.startsWith("content:", ignoreCase = true) ||
        raw.startsWith("data:", ignoreCase = true) ||
        raw.startsWith("android.resource:", ignoreCase = true)
    ) {
        return null
    }
    if (raw.startsWith("file:", ignoreCase = true)) {
        return runCatching { raw.toUri().filePath?.takeIf { it.isNotBlank() }?.toPath() }.getOrNull()
    }
    val looksLikeAbsolutePath = raw.startsWith("/") ||
        raw.startsWith("\\\\") ||
        (raw.length >= 3 && raw[0].isLetter() && raw[1] == ':' && (raw[2] == '\\' || raw[2] == '/'))
    return if (looksLikeAbsolutePath) runCatching { raw.toPath() }.getOrNull() else null
}

private fun readHeaderBytes(fileSystem: FileSystem, path: Path): ByteArray? = runCatching {
    val source = fileSystem.source(path)
    try {
        val buffer = Buffer()
        var total = 0L
        while (total < HEADER_PROBE_BYTES) {
            val read = source.read(buffer, HEADER_PROBE_BYTES - total)
            if (read <= 0L) break
            total += read
        }
        buffer.readByteArray()
    } finally {
        runCatching { source.close() }
    }
}.getOrNull()

fun hasMediaContainerMagic(bytes: ByteArray): Boolean {
    if (bytes.size >= 4) {
        // Matroska / WebM EBML header
        if (bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        ) return true
        // FLV
        if (bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'V'.code.toByte() && bytes[3] == 0x01.toByte()
        ) return true
        // Ogg
        if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
        ) return true
        // FLAC
        if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
        ) return true
        // MPEG-PS pack header
        if (bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x01.toByte() && bytes[3] == 0xBA.toByte()
        ) return true
    }
    // MP3 ID3v2 header
    if (bytes.size >= 3 &&
        bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
    ) return true
    // ASF / WMV / WMA GUID
    if (bytes.size >= 8 &&
        bytes[0] == 0x30.toByte() && bytes[1] == 0x26.toByte() &&
        bytes[2] == 0xB2.toByte() && bytes[3] == 0x75.toByte() &&
        bytes[4] == 0x8E.toByte() && bytes[5] == 0x66.toByte() &&
        bytes[6] == 0xCF.toByte() && bytes[7] == 0x11.toByte()
    ) return true
    // RIFF AVI / WAVE (explicitly excludes RIFF WEBP)
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
    ) {
        val form = ascii4(bytes, 8)
        if (form == "AVI " || form == "WAVE") return true
    }
    // ISO BMFF video/audio ftyp box (explicitly excludes HEIC/HEIF/AVIF image brands)
    if (bytes.size >= 12 && ascii4(bytes, 4) == "ftyp") {
        val brand = ascii4(bytes, 8)
        if (brand in MEDIA_FTYP_BRANDS) return true
    }
    return false
}

private fun ascii4(bytes: ByteArray, offset: Int): String =
    charArrayOf(
        (bytes[offset].toInt() and 0xFF).toChar(),
        (bytes[offset + 1].toInt() and 0xFF).toChar(),
        (bytes[offset + 2].toInt() and 0xFF).toChar(),
        (bytes[offset + 3].toInt() and 0xFF).toChar(),
    ).concatToString()

private fun safeExtension(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    if (dot < 0 || dot == fileName.lastIndex) return "none"
    return fileName.substring(dot + 1).lowercase().take(12)
}
