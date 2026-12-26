package dev.piko.desktop

import dev.piko.data.repository.isPlayableVideo
import dev.piko.data.repository.isPreviewableImage
import dev.piko.shared.data.*
import dev.piko.shared.PikoHome
import dev.piko.shared.i18n.tr
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakHash
import io.github.nihildigit.pikpak.TaskPhase
import io.github.nihildigit.pikpak.XunleiCid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.io.asSource
import kotlinx.io.buffered
import java.awt.Desktop
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import javax.imageio.ImageIO

class DesktopLocalFileAccess(private val scope: CoroutineScope, private val changed: (String) -> Unit, cacheDirectory: File = PikoHome.root.resolve("cache/local-media").toFile()) : LocalFileAccess {
    override val supportsWrite: Boolean get() = true
    private data class GcidCacheKey(val path: String, val size: Long, val modifiedMs: Long)
    private val cache = LocalMediaCache(cacheDirectory, scope, changed)
    private val gcidCache = ConcurrentHashMap<GcidCacheKey, String>()
    private val folderCovers = ConcurrentHashMap<String, String>()
    private val pendingCovers = ConcurrentHashMap.newKeySet<String>()
    private val generation = AtomicLong(0)
    private val coverLifecycle = Any()
    private companion object {
        const val NO_COVER = "\u0000"
        const val MAX_GCID_CACHE_ENTRIES = 16_384
        /** OpenJDK Windows Desktop.moveToTrash 内部用 _tcsncpy(..., 259) 拷贝路径，超过此长度会静默截断。 */
        const val WINDOWS_TRASH_MAX_PATH = 259
        val IS_WINDOWS: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val IS_LINUX: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("linux")
        val IS_CASE_INSENSITIVE_OS: Boolean = IS_WINDOWS || System.getProperty("os.name").orEmpty().lowercase().contains("mac")
        val WINDOWS_RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )
    }

    override fun cancelPending() {
        synchronized(coverLifecycle) {
            generation.incrementAndGet()
            pendingCovers.clear()
            folderCovers.clear()
        }
        cache.cancelPending()
    }
    private fun path(mount: LocalMount, location: LocalLocation): Path {
        require(location.mountId == mount.mountId)
        val root = Path.of(mount.localRootUriOrPath).toRealPath()
        val child = location.segments.fold(root) { path, part -> path.resolve(part) }.toRealPath()
        require(child.startsWith(root)) { "Local folder is not accessible" }
        return child
    }
    private fun stat(mount: LocalMount, location: LocalLocation, path: Path, attributes: BasicFileAttributes): FileStat {
        val directory = attributes.isDirectory
        val parent = location.parent?.id ?: mount.parentFolderId
        val base = FileStat(
            id = location.copy(directory = directory).id, parentId = parent, name = path.fileName.toString(),
            kind = if (directory) FileKind.FOLDER else FileKind.FILE,
            size = if (directory) "0" else attributes.size().toString(),
            modifiedTime = attributes.lastModifiedTime().toInstant().toString(),
            createdTime = attributes.creationTime().toInstant().toString(),
            phase = TaskPhase.COMPLETE, fileExtension = path.fileName.toString().substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" },
            params = mapOf("local_path" to path.toString()),
        )
        return when {
            base.isPreviewableImage() -> base.copy(thumbnailLink = path.toString())
            directory -> base.copy(thumbnailLink = folderCover(mount, location))
            else -> base
        }
    }

    override fun folderCover(mount: LocalMount, location: LocalLocation): String {
        val coverKey = "${mount.mountId}|${location.id}"
        synchronized(coverLifecycle) {
            folderCovers[coverKey]?.let { return if (it == NO_COVER) "" else it }
            val gen = generation.get()
            if (pendingCovers.add(coverKey)) scope.launch(Dispatchers.IO) {
                try {
                    if (generation.get() != gen) return@launch
                    val cover = peekFolderCover(mount, location, path(mount, location), gen)
                    var notifyParent: String? = null
                    synchronized(coverLifecycle) {
                        if (generation.get() == gen) {
                            if (folderCovers.size >= 2048) folderCovers.clear()
                            folderCovers[coverKey] = cover.ifEmpty { NO_COVER }
                            if (cover.isNotEmpty()) notifyParent = location.parent?.id ?: mount.parentFolderId
                        }
                    }
                    notifyParent?.let(changed)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    synchronized(coverLifecycle) {
                        if (generation.get() == gen) {
                            if (folderCovers.size >= 2048) folderCovers.clear()
                            folderCovers[coverKey] = NO_COVER
                        }
                    }
                } finally {
                    synchronized(coverLifecycle) { if (generation.get() == gen) pendingCovers.remove(coverKey) }
                }
            }
        }
        return ""
    }

    /**
     * 快速窥探本地文件夹内首个可展示图片或视频封面（最多深入一层子目录），供海报墙叠页文件夹卡片使用；
     * 仅从 IO 协程调用；视频经后台限流车道抽帧，完整结果由调用方写入内存并通知父目录。
     */
    private suspend fun peekFolderCover(mount: LocalMount, dirLocation: LocalLocation, dirPath: Path, gen: Long, depth: Int = 0): String {
        if (generation.get() != gen) return ""
        val subdirs = mutableListOf<Pair<LocalLocation, Path>>()
        var firstVideo: Pair<FileStat, LocalLocation>? = null
        Files.newDirectoryStream(dirPath).use { stream ->
            var scanned = 0
            for (child in stream) {
                if (++scanned > 48) break
                val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: continue
                if (attrs.isSymbolicLink) continue
                if (attrs.isOther && isReparseRedirect(child)) continue
                val name = child.fileName?.toString() ?: continue
                if (attrs.isRegularFile) {
                    if (name.isPreviewableImage()) return child.toString()
                    if (firstVideo == null && name.isPlayableVideo()) {
                        val childLoc = runCatching { dirLocation.child(name, directory = false) }.getOrNull() ?: continue
                        val videoStat = FileStat(
                            id = childLoc.id,
                            parentId = dirLocation.id,
                            name = name,
                            kind = FileKind.FILE,
                            size = attrs.size().toString(),
                            modifiedTime = attrs.lastModifiedTime().toInstant().toString(),
                            createdTime = attrs.creationTime().toInstant().toString(),
                            phase = TaskPhase.COMPLETE,
                            fileExtension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" },
                            params = mapOf("local_path" to child.toString()),
                        )
                        firstVideo = videoStat to childLoc
                    }
                } else if (attrs.isDirectory && depth < 1 && subdirs.size < 6) {
                    val subLoc = runCatching { dirLocation.child(name, directory = true) }.getOrNull() ?: continue
                    subdirs += subLoc to child
                }
            }
        }
        if (firstVideo != null) {
            val (videoStat, videoLocation) = firstVideo
            if (generation.get() != gen) return ""
            val enriched = cache.probe(videoStat) { output -> metadata(mount, videoLocation, videoStat, output, gen) }
            if (enriched.thumbnailLink.isNotBlank()) return enriched.thumbnailLink
        }
        if (depth < 1) {
            for ((subLoc, subPath) in subdirs) {
                val subCover = runCatching { peekFolderCover(mount, subLoc, subPath, gen, depth = depth + 1) }.getOrDefault("")
                if (subCover.isNotBlank()) return subCover
            }
        }
        return ""
    }
    override suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat> = listInternal(mount, location, enrich = true)
    override suspend fun listRaw(mount: LocalMount, location: LocalLocation): List<FileStat> = listInternal(mount, location, enrich = false)
    private suspend fun listInternal(mount: LocalMount, location: LocalLocation, enrich: Boolean): List<FileStat> = withContext(Dispatchers.IO) {
        try {
            Files.newDirectoryStream(path(mount, location)).use { entries ->
                entries.mapNotNull { child ->
                    // 链接既不作为目录遍历，也不暴露指向挂载范围外的文件。
                    val attributes = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return@mapNotNull null
                    if (attributes.isSymbolicLink || (!attributes.isDirectory && !attributes.isRegularFile)) return@mapNotNull null
                    if (attributes.isOther && isReparseRedirect(child)) return@mapNotNull null
                    val target = runCatching { location.child(child.fileName.toString(), attributes.isDirectory) }.getOrNull() ?: return@mapNotNull null
                    val file = stat(mount, target, child, attributes)
                    if (enrich) cache.enrich(file) { output -> metadata(mount, target, file, output) } else file
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            throw IllegalStateException("Local folder is not accessible", e)
        }
    }
    override suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String = withContext(Dispatchers.IO) {
        try {
            path(mount, location).toString()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            throw IllegalStateException("Local folder is not accessible", e)
        }
    }
    override suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat? = withContext(Dispatchers.IO) {
        try {
            val target = path(mount, location)
            val file = stat(mount, location, target, Files.readAttributes(target, BasicFileAttributes::class.java))
            cache.probe(file) { output -> metadata(mount, location, file, output) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            throw IllegalStateException("Local folder is not accessible", e)
        }
    }
    override suspend fun readBytes(mount: LocalMount, location: LocalLocation, maxBytes: Int): Pair<ByteArray, Long>? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0) return@withContext null
        try {
            val target = path(mount, location)
            val attrs = Files.readAttributes(target, BasicFileAttributes::class.java)
            if (attrs.isDirectory) return@withContext null
            val total = attrs.size()
            val limit = minOf(total, maxBytes.toLong()).toInt()
            if (limit <= 0) return@withContext ByteArray(0) to total
            Files.newInputStream(target, NOFOLLOW_LINKS).use { input ->
                val out = ByteArray(limit)
                var filled = 0
                while (filled < limit) {
                    val n = input.read(out, filled, limit - filled)
                    if (n <= 0) break
                    filled += n
                }
                (if (filled == limit) out else out.copyOf(filled)) to total
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            throw IllegalStateException("Local folder is not accessible", e)
        }
    }
    override suspend fun computeCid(mount: LocalMount, location: LocalLocation, size: Long): String? = withContext(Dispatchers.IO) {
        if (size <= 0L || location.directory) return@withContext null
        val target = resolveNonSymlink(mount, location) ?: return@withContext null
        val attrs = runCatching { Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return@withContext null
        if (!attrs.isRegularFile || attrs.size() != size) return@withContext null
        FileChannel.open(target, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            XunleiCid.of(size) { offset, length ->
                val buffer = ByteBuffer.allocate(length)
                var pos = offset
                while (buffer.hasRemaining()) {
                    val read = channel.read(buffer, pos)
                    if (read <= 0) break
                    pos += read
                }
                if (buffer.position() == length) buffer.array() else buffer.array().copyOf(buffer.position())
            }
        }
    }
    override suspend fun computeGcid(mount: LocalMount, location: LocalLocation, size: Long): String? = withContext(Dispatchers.IO) {
        if (size <= 0L || location.directory) return@withContext null
        val target = resolveNonSymlink(mount, location) ?: return@withContext null
        val attrs = runCatching { Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return@withContext null
        if (!attrs.isRegularFile || attrs.size() != size) return@withContext null
        val key = GcidCacheKey(target.toString(), size, attrs.lastModifiedTime().toMillis())
        gcidCache[key]?.let { return@withContext it }
        val context = currentCoroutineContext()
        val computed = Files.newInputStream(target, NOFOLLOW_LINKS).asSource().buffered().use { source ->
            PikPakHash.fromSource(source, size) {
                context.ensureActive()
            }
        }
        if (gcidCache.size >= MAX_GCID_CACHE_ENTRIES) gcidCache.clear()
        gcidCache[key] = computed
        computed
    }
    override suspend fun createFolder(mount: LocalMount, parent: LocalLocation, name: String): LocalLocation = withContext(Dispatchers.IO) {
        val next = validateChild(parent, name, directory = true)
        val parentPath = resolveNonSymlink(mount, parent)
            ?: throw LocalWriteException(tr("目标本地目录不存在或不可访问", "Destination local folder is unavailable", "保存先のローカルフォルダーにアクセスできません", "대상 로컬 폴더에 액세스할 수 없습니다", "目標本機目錄不存在或無法存取"))
        val target = parentPath.resolve(name)
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            throw LocalWriteException(tr("已存在同名文件或文件夹", "A file or folder with the same name already exists", "同じ名前のファイルまたはフォルダーが既に存在します", "같은 이름의 파일 또는 폴더가 이미 있습니다", "已存在同名檔案或資料夾"))
        }
        Files.createDirectory(target)
        invalidateFolderCover(mount, parent)
        next
    }
    override suspend fun rename(mount: LocalMount, location: LocalLocation, newName: String): LocalLocation = withContext(Dispatchers.IO) {
        val parent = location.parent ?: throw LocalWriteException(tr("不能重命名本地挂载根目录", "Cannot rename a mounted local root folder", "マウントされたローカルルートフォルダーは名前変更できません", "마운트된 로컬 루트 폴더는 이름을 변경할 수 없습니다", "無法重新命名本機掛載根目錄"))
        val next = validateChild(parent, newName, directory = location.directory)
        if (newName == location.segments.last()) return@withContext location
        val source = resolveNonSymlink(mount, location)
            ?: throw LocalWriteException(tr("目标文件不存在或不可访问", "File is unavailable", "ファイルにアクセスできません", "파일에 액세스할 수 없습니다", "目標檔案不存在或無法存取"))
        val target = source.parent.resolve(newName)
        // 仅当 target 与 source 解析为同一目录项时才视为仅大小写改名，避免把指向同一 inode 的硬链接误判为同一目录项。
        val sameDirectoryEntry = Files.exists(target, NOFOLLOW_LINKS) && isSameDirectoryEntry(source, target)
        if (Files.exists(target, NOFOLLOW_LINKS) && !sameDirectoryEntry) {
            throw LocalWriteException(tr("已存在同名文件或文件夹", "A file or folder with the same name already exists", "同じ名前のファイルまたはフォルダーが既に存在します", "같은 이름의 파일 또는 폴더가 이미 있습니다", "已存在同名檔案或資料夾"))
        }
        if (sameDirectoryEntry) {
            // Windows NTFS/ReFS 与 macOS APFS 上对同一目录项直接调用 Files.move（不带 ATOMIC_MOVE）是静默无操作，
            // 必须经短临时名两步跳板才能真正改变磁盘上的大小写。
            val tmp = uniqueTempSibling(source.parent)
            Files.move(source, tmp)
            try {
                Files.move(tmp, target)
            } catch (e: Exception) {
                runCatching { Files.move(tmp, source) }.onFailure { rollbackErr -> e.addSuppressed(rollbackErr) }
                throw e
            }
        } else {
            try {
                Files.move(source, target)
            } catch (_: FileAlreadyExistsException) {
                throw LocalWriteException(tr("已存在同名文件或文件夹", "A file or folder with the same name already exists", "同じ名前のファイルまたはフォルダーが既に存在します", "같은 이름의 파일 또는 폴더가 이미 있습니다", "已存在同名檔案或資料夾"))
            }
        }
        invalidateFolderCover(mount, parent)
        next
    }
    override suspend fun move(
        mount: LocalMount,
        locations: List<LocalLocation>,
        targetParent: LocalLocation,
        onMoved: (LocalLocation, LocalLocation) -> Unit,
    ): List<LocalLocation> = withContext(Dispatchers.IO) {
        if (locations.isEmpty()) return@withContext emptyList()
        val destDir = resolveNonSymlink(mount, targetParent)
            ?: throw LocalWriteException(tr("目标本地目录不存在或不可访问", "Destination local folder is unavailable", "保存先のローカルフォルダーにアクセスできません", "대상 로컬 폴더에 액세스할 수 없습니다", "目標本機目錄不存在或無法存取"))
        if (!Files.isDirectory(destDir, NOFOLLOW_LINKS)) {
            throw LocalWriteException(tr("目标路径不是文件夹", "Destination is not a folder", "移動先がフォルダーではありません", "대상이 폴더가 아닙니다", "目標路徑不是資料夾"))
        }
        val plannedNames = HashSet<String>(locations.size)
        val planned = locations.map { loc ->
            if (loc.mountId != mount.mountId || loc.segments.isEmpty()) {
                throw LocalWriteException(tr("不能移动本地挂载根目录", "Cannot move a mounted local root folder", "マウントされたローカルルートフォルダーは移動できません", "마운트된 로컬 루트 폴더는 이동할 수 없습니다", "無法移動本機掛載根目錄"))
            }
            if (loc.directory && isSelfOrAncestor(loc.segments, targetParent.segments)) {
                throw LocalWriteException(tr("不能将文件夹放入自身或其子目录", "Cannot move a folder into itself or its subfolders", "フォルダーを自身やそのサブフォルダーに移動できません", "폴더를 자기 자신이나 하위 폴더로 이동할 수 없습니다", "不能將資料夾放入自身或其子資料夾"))
            }
            val name = loc.segments.last()
            val next = validateChild(targetParent, name, directory = loc.directory)
            val source = resolveNonSymlink(mount, loc)
                ?: throw LocalWriteException(tr("源文件不存在或不可访问", "Source file is unavailable", "移動元のファイルにアクセスできません", "원본 파일에 액세스할 수 없습니다", "來源檔案不存在或無法存取"))
            val target = destDir.resolve(name)
            val alreadyThere = Files.exists(target, NOFOLLOW_LINKS) && isSameDirectoryEntry(source, target)
            val nameKey = if (IS_CASE_INSENSITIVE_OS) name.lowercase() else name
            if (!plannedNames.add(nameKey)) {
                throw LocalWriteException(tr("待移动项目中存在同名文件或文件夹", "Selected items contain duplicate names", "移動対象に同じ名前の項目が含まれています", "이동할 항목에 같은 이름이 중복되어 있습니다", "待移動項目中存在同名檔案或資料夾"))
            }
            if (!alreadyThere && Files.exists(target, NOFOLLOW_LINKS)) {
                throw LocalWriteException(tr("目标目录已存在同名项", "An item with the same name already exists in the destination", "移動先に同じ名前の項目が既に存在します", "대상 폴더에 같은 이름의 항목이 이미 있습니다", "目標目錄已存在同名項目"))
            }
            Triple(loc, source to target, next to alreadyThere)
        }
        val moved = mutableListOf<LocalLocation>()
        for ((loc, paths, nextInfo) in planned) {
            val (source, target) = paths
            val (next, alreadyThere) = nextInfo
            if (!alreadyThere) {
                Files.move(source, target)
            }
            loc.parent?.let { invalidateFolderCover(mount, it) }
            onMoved(loc, next)
            moved += next
        }
        invalidateFolderCover(mount, targetParent)
        moved
    }
    override suspend fun moveToTrash(mount: LocalMount, locations: List<LocalLocation>, onTrashed: (LocalLocation) -> Unit) = withContext(Dispatchers.IO) {
        if (locations.isEmpty()) return@withContext
        val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
        val desktopSupportsTrash = desktop != null && desktop.isSupported(Desktop.Action.MOVE_TO_TRASH)
        if (!desktopSupportsTrash && !IS_LINUX) {
            throw LocalWriteException(tr("当前系统不支持移入回收站，为避免误删已取消操作", "System trash is unavailable on this device. Cancelled to avoid permanent deletion", "この環境ではゴミ箱への移動に対応していないため、誤削除防止のため中止しました", "이 환경에서는 시스템 휴지통을 지원하지 않아 영구 삭제를 방지하기 위해 취소했습니다", "目前系統不支援移入資源回收筒，為避免誤刪已取消操作"))
        }
        // 同时选中父目录与子项时先剔除子项，避免父目录移入回收站后子项二次删除报错。
        val topLevelLocations = locations.filter { loc ->
            locations.none { other ->
                other != loc && other.directory && other.mountId == loc.mountId && isSelfOrAncestor(other.segments, loc.segments)
            }
        }
        val resolved = topLevelLocations.map { loc ->
            if (loc.mountId != mount.mountId || loc.segments.isEmpty()) {
                throw LocalWriteException(tr("不能删除本地挂载根目录，请使用取消挂载", "Cannot delete a mounted root folder. Unmount it instead", "マウントされたルートフォルダーは削除できません。マウント解除を使用してください", "마운트된 루트 폴더는 삭제할 수 없습니다. 마운트 해제를 사용해 주세요", "無法刪除本機掛載根目錄，請使用取消掛載"))
            }
            val target = resolveNonSymlink(mount, loc)
                ?: throw LocalWriteException(tr("目标文件不存在或不可访问", "File is unavailable", "ファイルにアクセスできません", "파일에 액세스할 수 없습니다", "目標檔案不存在或無法存取"))
            if (IS_WINDOWS) {
                val raw = target.toString()
                if (raw.length >= WINDOWS_TRASH_MAX_PATH) {
                    throw LocalWriteException(tr("文件路径过长，无法安全移入系统回收站", "File path is too long to safely move to the system recycle bin", "ファイルパスが長すぎるため、安全にゴミ箱へ移動できません", "파일 경로가 너무 길어 안전하게 시스템 휴지통으로 이동할 수 없습니다", "檔案路徑過長，無法安全移入系統資源回收筒"))
                }
                if (raw.startsWith("\\\\")) {
                    throw LocalWriteException(tr("网络共享路径不支持移入系统回收站，为避免永久删除已取消操作", "Network share paths do not support the system recycle bin. Cancelled to avoid permanent deletion", "ネットワーク共有パスはゴミ箱に対応していないため、完全削除防止のため中止しました", "네트워크 공유 경로는 휴지통을 지원하지 않아 영구 삭제를 방지하기 위해 취소했습니다", "網路共用路徑不支援移入系統資源回收筒，為避免永久刪除已取消操作"))
                }
            }
            loc to target
        }
        for ((loc, target) in resolved) {
            val ok = if (desktopSupportsTrash) {
                desktop.moveToTrash(target.toFile())
            } else {
                moveToTrashViaGio(target)
            }
            if (!ok) {
                throw LocalWriteException(tr("移入系统回收站失败，请检查文件是否被占用", "Failed to move file to system trash. Check whether it is in use", "ゴミ箱への移動に失敗しました。ファイルが使用中かどうか確認してください", "시스템 휴지통으로 이동하지 못했습니다. 파일이 사용 중인지 확인해 주세요", "移入系統資源回收筒失敗，請檢查檔案是否被佔用"))
            }
            onTrashed(loc)
            loc.parent?.let { invalidateFolderCover(mount, it) }
        }
    }
    private fun moveToTrashViaGio(target: Path): Boolean = runCatching {
        val process = ProcessBuilder("gio", "trash", "--", target.toString())
            .redirectErrorStream(true)
            .start()
        process.waitFor() == 0
    }.getOrDefault(false)
    private fun isSameDirectoryEntry(source: Path, target: Path): Boolean =
        runCatching { target.toRealPath(NOFOLLOW_LINKS) == source }.getOrDefault(false)
    private fun resolveNonSymlink(mount: LocalMount, location: LocalLocation): Path? {
        val root = runCatching { Path.of(mount.localRootUriOrPath).toRealPath() }.getOrNull() ?: return null
        var current = root
        for (segment in location.segments) {
            val next = current.resolve(segment)
            val attrs = runCatching { Files.readAttributes(next, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return null
            if (attrs.isSymbolicLink) return null
            if (attrs.isOther && isReparseRedirect(next)) return null
            current = next
        }
        val real = runCatching { current.toRealPath() }.getOrNull() ?: return null
        val realNoFollow = runCatching { current.toRealPath(NOFOLLOW_LINKS) }.getOrNull() ?: return null
        return real.takeIf { it == realNoFollow && it.startsWith(root) }
    }
    /** 识别 Windows NTFS 目录联接点（Junction）等重定向重解析点，同时不误伤 OneDrive 云占位文件。 */
    private fun isReparseRedirect(path: Path): Boolean {
        val followed = runCatching { path.toRealPath() }.getOrNull() ?: return true
        val noFollow = runCatching { path.toRealPath(NOFOLLOW_LINKS) }.getOrNull() ?: return true
        return followed != noFollow
    }
    private fun uniqueTempSibling(parent: Path): Path {
        while (true) {
            val candidate = parent.resolve(".piko-rename-${System.nanoTime()}.tmp")
            if (!Files.exists(candidate, NOFOLLOW_LINKS)) return candidate
        }
    }
    private fun validateChild(parent: LocalLocation, name: String, directory: Boolean): LocalLocation {
        val cleaned = name.trimStart().trimEnd { it.isWhitespace() || it == '.' }
        if (cleaned != name || cleaned.isEmpty() || DriveNames.clean(cleaned) != cleaned) {
            throw LocalWriteException(tr("文件名含有无效字符或为空", "File name is empty or contains invalid characters", "ファイル名が空か、使用できない文字が含まれています", "파일 이름이 비어 있거나 잘못된 문자가 포함되어 있습니다", "檔案名稱含有無效字元或為空"))
        }
        if (IS_WINDOWS) {
            val baseUpper = cleaned.substringBefore('.').uppercase()
            if (baseUpper in WINDOWS_RESERVED_NAMES) {
                throw LocalWriteException(tr("文件名使用了系统保留名称", "File name uses a reserved system name", "ファイル名にシステム予約語が含まれています", "파일 이름에 시스템 예약어가 포함되어 있습니다", "檔案名稱使用了系統保留名稱"))
            }
        }
        return runCatching { parent.child(name, directory = directory) }.getOrElse {
            throw LocalWriteException(tr("文件名含有无效字符或为空", "File name is empty or contains invalid characters", "ファイル名が空か、使用できない文字が含まれています", "파일 이름이 비어 있거나 잘못된 문자가 포함되어 있습니다", "檔案名稱含有無效字元或為空"))
        }
    }
    private fun isSelfOrAncestor(ancestor: List<String>, descendant: List<String>): Boolean =
        ancestor.size <= descendant.size && ancestor.indices.all { ancestor[it] == descendant[it] }
    private fun invalidateFolderCover(mount: LocalMount, folder: LocalLocation) {
        synchronized(coverLifecycle) {
            folderCovers.remove("${mount.mountId}|${folder.id}")
            folder.parent?.let { folderCovers.remove("${mount.mountId}|${it.id}") }
            folderCovers.remove("${mount.mountId}|${mount.location.id}")
        }
    }
    private suspend fun metadata(mount: LocalMount, location: LocalLocation, file: FileStat, output: File, gen: Long = generation.get()): LocalMediaMetadata? {
        val context = currentCoroutineContext()
        if (!context.isActive || generation.get() != gen) throw CancellationException("Local media probe cancelled")
        val verified = path(mount, location)
        if (file.isPlayableVideo()) return FileChannel.open(verified, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            dev.piko.desktop.media.probeLocalVideo(channel, output, cancelled = { !context.isActive || generation.get() != gen })
        }
        if (!file.isPreviewableImage()) return null
        Files.newInputStream(verified, NOFOLLOW_LINKS).use { source ->
            ImageIO.createImageInputStream(source).use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.input = input
                    val swaps = Files.newInputStream(path(mount, location), NOFOLLOW_LINKS).buffered().use(::localImageSwapsAxes)
                    return if (swaps) LocalMediaMetadata(reader.getHeight(0), reader.getWidth(0)) else LocalMediaMetadata(reader.getWidth(0), reader.getHeight(0))
                } finally { reader.dispose() }
            }
        }
    }
}
