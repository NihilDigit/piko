package dev.piko.shared.media.player

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicLong

data class OpenTypeFontFace(
    val familyName: String,
    val ttcIndex: Int,
    val aliases: Set<String> = setOf(familyName),
)

/**
 * 解析 OpenType / TrueType 字体文件（`.ttf` / `.otf` / `.ttc`）的 `name` 表，提取各子字体的主族名、
 * 本地化别名及 `.ttc` 索引（优先 Typographic Family Name ID 16，回退 Family Name ID 1），
 * 确保与 libass / fontconfig / DirectWrite 所识别的字体族名一致。
 */
object OpenTypeFontParser {
    val SUPPORTED_EXTENSIONS: Set<String> = setOf("ttf", "otf", "ttc")
    const val DEFAULT_MAX_IMPORT_BYTES: Long = 128L * 1024 * 1024

    fun isSupportedFontExtension(ext: String): Boolean = ext.trim().lowercase() in SUPPORTED_EXTENSIONS

    fun detectExtensionFromHeader(header: ByteArray, length: Int = header.size): String? {
        if (length < 4) return null
        val magic = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        return when (magic) {
            0x74746366 -> "ttc"
            0x4F54544F -> "otf"
            0x00010000, 0x74727565 -> "ttf"
            else -> null
        }
    }

    fun extractFamilyNames(file: File): List<String> =
        extractFontFaces(file).map { it.familyName }.distinctBy { it.lowercase() }

    fun extractFontFaces(file: File): List<OpenTypeFontFace> {
        if (!file.isFile) return emptyList()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 12L) return@use emptyList()
                val tag = raf.readInt()
                if (tag == 0x74746366) { // 'ttcf' TrueType Collection
                    raf.skipBytes(4) // version
                    val rawCount = raf.readInt()
                    if (rawCount <= 0) return@use emptyList()
                    val numFonts = rawCount.coerceAtMost(64)
                    if (12L + numFonts.toLong() * 4L > fileLen) return@use emptyList()
                    val offsets = IntArray(numFonts) { raf.readInt() }
                    val faces = ArrayList<OpenTypeFontFace>(numFonts)
                    val seenFamilies = HashSet<String>()
                    for (index in offsets.indices) {
                        val offset = offsets[index].toLong() and 0xFFFFFFFFL
                        if (offset > 0L && offset + 12L <= fileLen) {
                            val face = readSfntFontFace(raf, offset, fileLen, ttcIndex = index) ?: continue
                            if (seenFamilies.add(face.familyName.lowercase())) {
                                faces += face
                            }
                        }
                    }
                    return@use faces
                }
                listOfNotNull(readSfntFontFace(raf, 0L, fileLen, ttcIndex = 0))
            }
        }.getOrDefault(emptyList())
    }

    private fun readSfntFontFace(
        raf: RandomAccessFile,
        baseOffset: Long,
        fileLen: Long,
        ttcIndex: Int,
    ): OpenTypeFontFace? {
        if (baseOffset < 0L || baseOffset + 12L > fileLen) return null
        raf.seek(baseOffset)
        val sfntVersion = raf.readInt()
        if (sfntVersion != 0x00010000 && sfntVersion != 0x4F54544F && sfntVersion != 0x74727565) return null
        val numTables = raf.readUnsignedShort().coerceAtMost(256)
        raf.skipBytes(6) // searchRange, entrySelector, rangeShift
        var nameTableOffset = -1L
        var nameTableLength = 0
        for (i in 0 until numTables) {
            if (raf.filePointer + 16L > fileLen) break
            val tableTag = raf.readInt()
            raf.skipBytes(4) // checksum
            val offset = raf.readInt().toLong() and 0xFFFFFFFFL
            val length = raf.readInt()
            if (tableTag == 0x6E616D65) { // 'name'
                nameTableOffset = offset
                nameTableLength = length
                break
            }
        }
        if (nameTableOffset <= 0L || nameTableLength <= 6 || nameTableOffset + nameTableLength > fileLen) return null
        // Limit single name table read to 256 KiB to avoid excessive allocation on malformed files.
        val readLen = minOf(nameTableLength, 256 * 1024)
        val bytes = ByteArray(readLen)
        raf.seek(nameTableOffset)
        raf.readFully(bytes)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        buf.short // format
        val count = buf.short.toInt() and 0xFFFF
        val stringOffset = buf.short.toInt() and 0xFFFF
        var bestTypographic: String? = null
        var bestFamily: String? = null
        var bestTypographicScore = -1
        var bestFamilyScore = -1
        val aliases = LinkedHashSet<String>()
        for (i in 0 until count) {
            if (buf.remaining() < 12) break
            val platformId = buf.short.toInt() and 0xFFFF
            val encodingId = buf.short.toInt() and 0xFFFF
            val languageId = buf.short.toInt() and 0xFFFF
            val nameId = buf.short.toInt() and 0xFFFF
            val length = buf.short.toInt() and 0xFFFF
            val offset = buf.short.toInt() and 0xFFFF
            if (nameId != 1 && nameId != 16) continue
            val start = stringOffset + offset
            if (start < 0 || length <= 0 || start + length > bytes.size) continue
            val decoded = decodeNameBytes(bytes, start, length, platformId, encodingId)
                ?.replace("\u0000", "")
                ?.trim { it <= ' ' || it.isWhitespace() }
                ?.takeIf { it.isNotEmpty() }
                ?: continue
            aliases += decoded
            val score = when {
                platformId == 3 && languageId == 0x0409 -> 4 // Windows English US
                platformId == 3 && (encodingId == 1 || encodingId == 10 || encodingId == 0) -> 3
                platformId == 3 -> 2
                platformId == 0 -> 2
                platformId == 1 && languageId == 0 -> 1
                else -> 0
            }
            if (nameId == 16 && score > bestTypographicScore) {
                bestTypographic = decoded
                bestTypographicScore = score
            } else if (nameId == 1 && score > bestFamilyScore) {
                bestFamily = decoded
                bestFamilyScore = score
            }
        }
        val primary = bestTypographic ?: bestFamily ?: return null
        return OpenTypeFontFace(familyName = primary, ttcIndex = ttcIndex, aliases = aliases)
    }

    private fun decodeNameBytes(
        bytes: ByteArray,
        start: Int,
        length: Int,
        platformId: Int,
        encodingId: Int,
    ): String? = when (platformId) {
        0 -> String(bytes, start, length, Charsets.UTF_16BE)
        3 -> when (encodingId) {
            0, 1, 10 -> String(bytes, start, length, Charsets.UTF_16BE)
            2 -> decodeCharsetOrNull(bytes, start, length, "Shift_JIS")
            3 -> decodeCharsetOrNull(bytes, start, length, "GB18030")
            4 -> decodeCharsetOrNull(bytes, start, length, "Big5")
            5 -> decodeCharsetOrNull(bytes, start, length, "EUC-KR")
            else -> null
        }
        1 -> if (encodingId == 0) String(bytes, start, length, Charsets.ISO_8859_1) else null
        else -> null
    }

    private fun decodeCharsetOrNull(bytes: ByteArray, start: Int, length: Int, name: String): String? =
        runCatching { String(bytes, start, length, Charset.forName(name)) }.getOrNull()
}

data class ImportedSubtitleFont(
    val familyName: String,
    val fileName: String,
    val file: File,
    val ttcIndex: Int = 0,
    val aliases: Set<String> = setOf(familyName),
) {
    fun matchesFamily(requested: String): Boolean {
        val target = requested.trim()
        if (target.isEmpty()) return false
        return familyName.equals(target, ignoreCase = true) ||
            aliases.any { it.equals(target, ignoreCase = true) }
    }
}

/**
 * 管理用户导入的本地字幕字体目录（供 libmpv `sub-fonts-dir` / fontconfig 与 Compose 预览共用）。
 */
class ImportedSubtitleFontStore(
    val dir: File,
) {
    @Volatile
    private var cached: List<ImportedSubtitleFont>? = null

    private val versionCounter = AtomicLong(0L)

    /** 仅在字体目录完成初始扫描、导入或删除时递增，供播放后端做 O(1) 变更判断而无需逐帧 stat 磁盘。 */
    val version: Long
        get() = versionCounter.get()

    fun listFonts(): List<ImportedSubtitleFont> {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return@synchronized it }
            val result = scanDirectory()
            cached = result
            versionCounter.incrementAndGet()
            result
        }
    }

    fun findEntryByFamily(familyName: String): ImportedSubtitleFont? {
        val target = familyName.trim()
        if (target.isEmpty()) return null
        return listFonts().firstOrNull { it.matchesFamily(target) && it.file.isFile }
    }

    fun findFileByFamily(familyName: String): File? = findEntryByFamily(familyName)?.file

    fun findFamily(requested: String): String? = findEntryByFamily(requested)?.familyName

    fun importFromFile(source: File): Result<ImportedSubtitleFont> = runCatching {
        require(source.isFile) { "Font file does not exist" }
        source.inputStream().use { stream ->
            importFromStream(source.name, stream).getOrThrow()
        }
    }

    fun importFromBytes(originalFileName: String, bytes: ByteArray): Result<ImportedSubtitleFont> =
        importFromStream(originalFileName, bytes.inputStream())

    /**
     * 先验证前 4 字节 OpenType/TTC 魔数再流式写入 `.tmp` 临时文件（默认上限 128 MiB），
     * 避免大文件或误选非字体文件整包读入堆触发 OOM，并防止半写入文件被并发扫描为 `.ttf`。
     */
    fun importFromStream(
        originalFileName: String,
        stream: InputStream,
        maxBytes: Long = OpenTypeFontParser.DEFAULT_MAX_IMPORT_BYTES,
    ): Result<ImportedSubtitleFont> = runCatching {
        val header = ByteArray(4)
        var headerRead = 0
        while (headerRead < 4) {
            val n = stream.read(header, headerRead, 4 - headerRead)
            if (n <= 0) break
            headerRead += n
        }
        val detectedExt = OpenTypeFontParser.detectExtensionFromHeader(header, headerRead)
            ?: error("Unsupported font format")
        val ext = originalFileName.substringAfterLast('/', originalFileName)
            .substringAfterLast('\\')
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { OpenTypeFontParser.isSupportedFontExtension(it) }
            ?: detectedExt
        dir.mkdirs()
        val temp = File.createTempFile("piko-font-import-", ".tmp", dir)
        try {
            var totalWritten = 0L
            temp.outputStream().use { out ->
                out.write(header, 0, headerRead)
                totalWritten += headerRead
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    totalWritten += read
                    if (totalWritten > maxBytes) {
                        error("Font file exceeds size limit (${maxBytes / (1024 * 1024)} MiB)")
                    }
                    out.write(buffer, 0, read)
                }
            }
            val faces = OpenTypeFontParser.extractFontFaces(temp)
            val primaryFace = faces.firstOrNull()
                ?: error("Unable to read OpenType font family name")
            synchronized(this) {
                val safeName = sanitizeTargetFileName(originalFileName.ifBlank { "${primaryFace.familyName}.$ext" }, ext)
                var dest = resolveTargetFile(safeName, primaryFace.familyName)
                if (dest.exists() && !dest.delete()) {
                    // Windows 播放期 libmpv 可能正占用旧字体文件句柄，自动退回分配不冲突的新文件名
                    dest = allocateFreshFileName(safeName)
                }
                if (!temp.renameTo(dest)) {
                    temp.copyTo(dest, overwrite = true)
                    temp.delete()
                }
                val refreshed = scanDirectory()
                cached = refreshed
                versionCounter.incrementAndGet()
                refreshed.firstOrNull { it.file == dest && it.matchesFamily(primaryFace.familyName) }
                    ?: ImportedSubtitleFont(
                        familyName = primaryFace.familyName,
                        fileName = dest.name,
                        file = dest,
                        ttcIndex = primaryFace.ttcIndex,
                        aliases = primaryFace.aliases,
                    )
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    fun deleteByFamily(familyName: String): Boolean {
        val target = familyName.trim()
        if (target.isEmpty()) return false
        return synchronized(this) {
            val files = dir.listFiles().orEmpty()
            var removed = false
            for (file in files) {
                if (!file.isFile) continue
                if (!OpenTypeFontParser.isSupportedFontExtension(file.extension)) continue
                val faces = OpenTypeFontParser.extractFontFaces(file)
                if (faces.any { face ->
                        face.familyName.equals(target, ignoreCase = true) ||
                            face.aliases.any { it.equals(target, ignoreCase = true) }
                    }
                ) {
                    if (file.delete()) removed = true
                }
            }
            if (removed) {
                cached = scanDirectory()
                versionCounter.incrementAndGet()
            }
            removed
        }
    }

    private fun scanDirectory(): List<ImportedSubtitleFont> {
        if (!dir.isDirectory) return emptyList()
        val seen = LinkedHashMap<String, ImportedSubtitleFont>()
        val files = dir.listFiles().orEmpty().sortedBy { it.name.lowercase() }
        for (file in files) {
            if (!file.isFile) continue
            if (!OpenTypeFontParser.isSupportedFontExtension(file.extension)) continue
            val faces = OpenTypeFontParser.extractFontFaces(file)
            for (face in faces) {
                val name = face.familyName.trim()
                if (name.isEmpty()) continue
                seen.putIfAbsent(
                    name.lowercase(),
                    ImportedSubtitleFont(
                        familyName = name,
                        fileName = file.name,
                        file = file,
                        ttcIndex = face.ttcIndex,
                        aliases = face.aliases,
                    ),
                )
            }
        }
        return seen.values.sortedBy { it.familyName.lowercase() }
    }

    private fun resolveTargetFile(safeName: String, familyName: String): File {
        val candidate = File(dir, safeName)
        if (!candidate.exists() || matchesAnyFace(candidate, familyName)) return candidate
        val stem = safeName.substringBeforeLast('.', safeName)
        val ext = safeName.substringAfterLast('.', "ttf")
        var idx = 2
        while (true) {
            val next = File(dir, "${stem}_$idx.$ext")
            if (!next.exists() || matchesAnyFace(next, familyName)) return next
            idx++
        }
    }

    private fun allocateFreshFileName(safeName: String): File {
        val stem = safeName.substringBeforeLast('.', safeName)
        val ext = safeName.substringAfterLast('.', "ttf")
        var idx = 2
        while (true) {
            val next = File(dir, "${stem}_$idx.$ext")
            if (!next.exists()) return next
            idx++
        }
    }

    private fun matchesAnyFace(file: File, familyName: String): Boolean =
        OpenTypeFontParser.extractFontFaces(file).any { face ->
            face.familyName.equals(familyName, ignoreCase = true) ||
                face.aliases.any { it.equals(familyName, ignoreCase = true) }
        }

    private fun sanitizeTargetFileName(rawName: String, ext: String): String {
        val leaf = rawName.substringAfterLast('/').substringAfterLast('\\')
        val base = leaf.substringBeforeLast('.', leaf)
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]"""), "_")
            .trim()
            .ifEmpty { "custom-font" }
            .take(80)
        return "$base.$ext"
    }
}
