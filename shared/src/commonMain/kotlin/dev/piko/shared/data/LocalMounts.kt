package dev.piko.shared.data

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFolder
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.uuid.Uuid

@Serializable
data class LocalMount(
    val mountId: String,
    val account: String,
    val parentFolderId: String,
    val localRootUriOrPath: String,
    val fallbackName: String,
    val createdAtMs: Long,
    val pinned: Boolean = false,
) {
    val location: LocalLocation get() = LocalLocation(mountId)
    fun toFileStat(thumbnailLink: String = "") = FileStat(id = location.id, name = fallbackName, parentId = parentFolderId,
        kind = io.github.nihildigit.pikpak.FileKind.FOLDER, thumbnailLink = thumbnailLink,
        params = mapOf("local_path" to localRootUriOrPath),
        createdTime = kotlin.time.Instant.fromEpochMilliseconds(createdAtMs).toString())
}

data class LocalMountOutcome(val mount: LocalMount, val alreadyMounted: Boolean)

/** 将存储的本机路径或 Android SAF URI 转换为适合在属性面板展示的人类可读路径。 */
fun formatLocalPathForDisplay(raw: String): String {
    if (!raw.startsWith("content://")) return raw
    val marker = when {
        "/document/" in raw -> raw.substringAfterLast("/document/")
        "/tree/" in raw -> raw.substringAfterLast("/tree/")
        else -> return raw
    }.substringBefore('?').substringBefore('#')
    val decoded = decodePercentUtf8(marker)
    return when {
        decoded.startsWith("primary:") -> decoded.removePrefix("primary:").ifEmpty { "/" }
        decoded.startsWith("home:") -> "Documents/" + decoded.removePrefix("home:")
        else -> decoded
    }
}

private fun decodePercentUtf8(encoded: String): String {
    if ('%' !in encoded) return encoded
    val out = ByteArray(encoded.length)
    var writeIdx = 0
    var i = 0
    while (i < encoded.length) {
        val c = encoded[i]
        if (c == '%' && i + 2 < encoded.length) {
            val hi = encoded[i + 1].digitToIntOrNull(16)
            val lo = encoded[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) {
                out[writeIdx++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        val bytes = c.toString().encodeToByteArray()
        bytes.copyInto(out, writeIdx)
        writeIdx += bytes.size
        i++
    }
    return out.decodeToString(0, writeIdx)
}
/** 本地挂载写操作的可展示异常（不含本机绝对路径，可直接透传给界面提示）。 */
class LocalWriteException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 平台文件访问：默认仅提供读取与元数据探测；桌面端通过 [supportsWrite] 显式开放受控的本地目录写入与系统回收站。 */
interface LocalFileAccess {
    val supportsWrite: Boolean get() = false
    suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat>
    /** 供递归扫描（查重、按番号规范命名）使用的轻量目录枚举，跳过后台媒体探测与封面生成。 */
    suspend fun listRaw(mount: LocalMount, location: LocalLocation): List<FileStat> = list(mount, location)
    suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String
    suspend fun subtitlePath(mount: LocalMount, location: LocalLocation): String = playbackPath(mount, location)
    suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat?
    suspend fun readBytes(mount: LocalMount, location: LocalLocation, maxBytes: Int): Pair<ByteArray, Long>? = null
    suspend fun computeCid(mount: LocalMount, location: LocalLocation, size: Long): String? = null
    suspend fun computeGcid(mount: LocalMount, location: LocalLocation, size: Long): String? = null
    suspend fun createFolder(mount: LocalMount, parent: LocalLocation, name: String): LocalLocation {
        throw LocalWriteException(dev.piko.shared.i18n.tr("当前平台本地挂载为只读", "Local mounts are read-only on this platform", "このプラットフォームのローカルマウントは読み取り専用です", "이 플랫폼에서는 로컬 마운트가 읽기 전용입니다", "目前平台的本機掛載為唯讀"))
    }
    suspend fun rename(mount: LocalMount, location: LocalLocation, newName: String): LocalLocation {
        throw LocalWriteException(dev.piko.shared.i18n.tr("当前平台本地挂载为只读", "Local mounts are read-only on this platform", "このプラットフォームのローカルマウントは読み取り専用です", "이 플랫폼에서는 로컬 마운트가 읽기 전용입니다", "目前平台的本機掛載為唯讀"))
    }
    suspend fun move(
        mount: LocalMount,
        locations: List<LocalLocation>,
        targetParent: LocalLocation,
        onMoved: (LocalLocation, LocalLocation) -> Unit = { _, _ -> },
    ): List<LocalLocation> {
        throw LocalWriteException(dev.piko.shared.i18n.tr("当前平台本地挂载为只读", "Local mounts are read-only on this platform", "このプラットフォームのローカルマウントは読み取り専用です", "이 플랫폼에서는 로컬 마운트가 읽기 전용입니다", "目前平台的本機掛載為唯讀"))
    }
    suspend fun moveToTrash(mount: LocalMount, locations: List<LocalLocation>, onTrashed: (LocalLocation) -> Unit = {}) {
        throw LocalWriteException(dev.piko.shared.i18n.tr("当前平台本地挂载为只读", "Local mounts are read-only on this platform", "このプラットフォームのローカルマウントは読み取り専用です", "이 플랫폼에서는 로컬 마운트가 읽기 전용입니다", "目前平台的本機掛載為唯讀"))
    }
    fun folderCover(mount: LocalMount, location: LocalLocation = mount.location): String = ""
    fun cancelPending() {}
}

/** 挂载表属于设备，表内显式按账号隔离，不进入网盘设置同步。 */
class LocalMounts(
    private val preferences: PikoUserPreferences?,
    private val account: () -> String?,
    private val changed: (Set<String>) -> Unit,
    scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    /** 进程期本地子目录路径重写与失效记录（受 pathHistoryLock 同步；落到新路径时自动清除同 from 旧规则避免重放翻转）。 */
    private val pathHistoryLock = Any()
    private val dirRewrites = mutableListOf<Pair<LocalLocation, LocalLocation>>()
    private val removedDirs = mutableSetOf<LocalLocation>()
    var access: LocalFileAccess? = null
    val supportsWrite: Boolean get() = access?.supportsWrite == true
    private val state = kotlinx.coroutines.flow.MutableStateFlow<List<LocalMount>>(emptyList())
    val flow: kotlinx.coroutines.flow.StateFlow<List<LocalMount>> = state
    private var cached: List<LocalMount>
        get() = state.value
        set(value) { state.value = value }
    private companion object {
        const val TAG = "LocalMounts"
    }

    init {
        scope.launch {
            preferences?.localMountsFlow?.collect { raw ->
                val next = runCatching { json.decodeFromString<List<LocalMount>>(raw.ifBlank { "[]" }) }
                    .onFailure { err ->
                        PikoLog.w(
                            TAG,
                            "Corrupted local mounts preference; resetting mount list (chars=${raw.length}, error=${err::class.simpleName})",
                            err.takeIf { it !is SerializationException },
                        )
                    }
                    .getOrDefault(emptyList())
                val old = cached
                cached = next
                changed((old + next).filter { it.account == account() }.mapTo(mutableSetOf()) { it.parentFolderId })
            }
        }
    }
    private fun toRootStat(mount: LocalMount): FileStat =
        mount.toFileStat(thumbnailLink = runCatching { access?.folderCover(mount, mount.location).orEmpty() }.getOrDefault(""))

    fun cachedRoots(parentId: String): List<FileStat> =
        cached.filter { it.account == account() && it.parentFolderId == parentId }.map(::toRootStat)
    private suspend fun read(): List<LocalMount> = runSuspendCatching {
        val raw = preferences?.localMountsFlow?.first().orEmpty()
        json.decodeFromString<List<LocalMount>>(raw.ifBlank { "[]" })
    }.onFailure { err ->
        PikoLog.w(
            TAG,
            "Failed to read local mounts preference; falling back to empty list (error=${err::class.simpleName})",
            err.takeIf { it !is SerializationException },
        )
    }.getOrDefault(emptyList())

    suspend fun all(): List<LocalMount> = read().also { cached = it }.filter { it.account == account() }
    fun isMountedCached(folderId: String): Boolean {
        if (!LocalLocation.isLocal(folderId)) return true
        val location = LocalLocation.of(folderId) ?: return false
        return cached.any { it.account == account() && it.mountId == location.mountId }
    }

    fun findCached(id: String): LocalMount? = LocalLocation.of(id)?.let { location -> cached.firstOrNull { it.account == account() && it.mountId == location.mountId } }
    suspend fun find(id: String): LocalMount? = LocalLocation.of(id)?.let { location -> all().firstOrNull { it.mountId == location.mountId } }
    suspend fun roots(parentId: String): List<FileStat> = all().filter { it.parentFolderId == parentId }.map(::toRootStat)
    suspend fun mount(parentId: String, path: String, name: String): LocalMount =
        mountOrExisting(parentId, path, name).mount

    suspend fun mountOrExisting(parentId: String, path: String, name: String): LocalMountOutcome = lock.withLock {
        require(isDriveFolderId(parentId))
        val owner = requireNotNull(account())
        val currentEntries = read()
        val existing = currentEntries.firstOrNull {
            it.account == owner && it.parentFolderId == parentId && it.localRootUriOrPath == path
        }
        if (existing != null) {
            cached = currentEntries
            return@withLock LocalMountOutcome(existing, alreadyMounted = true)
        }
        val entry = LocalMount(Uuid.random().toString(), owner, parentId, path, name, Clock.System.now().toEpochMilliseconds())
        val entries = currentEntries + entry
        check(owner == account())
        runSuspendCatching { requireNotNull(preferences).saveLocalMounts(json.encodeToString(entries)) }
            .onFailure { err -> PikoLog.w(TAG, "Failed to persist new local mount ${entry.mountId} (acct=${logAccountSlot(owner)}, error=${err::class.simpleName})") }
            .getOrThrow()
        cached = entries
        changed(setOf(parentId))
        PikoLog.i(TAG, "Mounted local folder (mount=${entry.mountId}, parent=${logFolder(parentId)}, acct=${logAccountSlot(owner)})")
        LocalMountOutcome(entry, alreadyMounted = false)
    }
    suspend fun pin(id: String, pinned: Boolean) = lock.withLock {
        val entry = find(id) ?: return@withLock
        val entries = read().map { if (it.account == entry.account && it.mountId == entry.mountId) it.copy(pinned = pinned) else it }
        if (entry.account != account()) return@withLock
        runSuspendCatching { preferences?.saveLocalMounts(json.encodeToString(entries)) }
            .onFailure { err -> PikoLog.w(TAG, "Failed to persist pin=$pinned for local mount ${entry.mountId} (error=${err::class.simpleName})") }
            .getOrThrow()
        cached = entries
    }
    fun restoredStack(stack: List<PikoPathBreadcrumb>): List<PikoPathBreadcrumb> {
        val out = ArrayList<PikoPathBreadcrumb>(stack.size)
        for (crumb in stack) {
            if (!LocalLocation.isLocal(crumb.id)) {
                out.add(crumb)
                continue
            }
            if (!isMountedCached(crumb.id)) break
            val loc = LocalLocation.of(crumb.id) ?: break
            val rewritten = rewriteLocalLocation(loc)
            if (isRemovedDir(rewritten)) break
            val nextName = rewritten.segments.lastOrNull() ?: crumb.name
            out.add(if (rewritten.id == crumb.id && nextName == crumb.name) crumb else PikoPathBreadcrumb(rewritten.id, nextName))
        }
        return out
    }
    private fun rewriteLocalLocation(loc: LocalLocation): LocalLocation {
        val snapshot = synchronized(pathHistoryLock) { dirRewrites.toList() }
        var current = loc
        for ((from, to) in snapshot) {
            if (current.mountId == from.mountId && current.segments.size >= from.segments.size &&
                from.segments.indices.all { current.segments[it] == from.segments[it] }
            ) {
                current = current.copy(segments = to.segments + current.segments.drop(from.segments.size))
            }
        }
        return current
    }
    private fun isRemovedDir(loc: LocalLocation): Boolean = synchronized(pathHistoryLock) {
        removedDirs.any { removed ->
            loc.mountId == removed.mountId && loc.segments.size >= removed.segments.size &&
                removed.segments.indices.all { loc.segments[it] == removed.segments[it] }
        }
    }
    private fun clearStaleRulesFor(target: LocalLocation) {
        synchronized(pathHistoryLock) {
            removedDirs.removeAll { it.mountId == target.mountId && it.segments == target.segments }
            // 新目录占据 target 路径后，清除以 target 为起点的旧重写规则，防止后续刷新将新目录误重定向或来回翻转。
            dirRewrites.removeAll { (from, _) ->
                from.mountId == target.mountId && from.segments.size >= target.segments.size &&
                    target.segments.indices.all { from.segments[it] == target.segments[it] }
            }
        }
    }
    private fun recordDirRewrite(from: LocalLocation, to: LocalLocation) {
        if (!from.directory || from == to) return
        synchronized(pathHistoryLock) {
            removedDirs.removeAll { it.mountId == to.mountId && it.segments == to.segments }
            dirRewrites.removeAll { (oldFrom, _) ->
                oldFrom.mountId == to.mountId && oldFrom.segments == to.segments
            }
            dirRewrites.add(from to to)
            if (dirRewrites.size > 512) dirRewrites.removeAt(0)
        }
    }
    private fun recordDirRemoved(loc: LocalLocation) {
        if (!loc.directory) return
        synchronized(pathHistoryLock) {
            removedDirs.add(loc)
            if (removedDirs.size > 512) removedDirs.remove(removedDirs.first())
        }
    }
    fun notifyChanged(folders: Set<String>) {
        if (folders.isNotEmpty()) changed(folders)
    }
    suspend fun unmount(id: String) = lock.withLock {
        val entry = find(id) ?: return@withLock
        val entries = read().filterNot { it.mountId == entry.mountId && it.account == entry.account }
        if (entry.account != account()) return@withLock
        runSuspendCatching { preferences?.saveLocalMounts(json.encodeToString(entries)) }
            .onFailure { err -> PikoLog.w(TAG, "Failed to persist unmount for ${entry.mountId} (error=${err::class.simpleName})") }
            .getOrThrow()
        cached = entries
        synchronized(pathHistoryLock) {
            dirRewrites.removeAll { it.first.mountId == entry.mountId }
            removedDirs.removeAll { it.mountId == entry.mountId }
        }
        changed(setOf(entry.parentFolderId, entry.location.id))
        PikoLog.i(TAG, "Unmounted local folder (mount=${entry.mountId}, parent=${logFolder(entry.parentFolderId)}, acct=${logAccountSlot(entry.account)})")
    }
    suspend fun list(id: String): List<FileStat> {
        val location = requireNotNull(LocalLocation.of(id))
        val mount = find(id) ?: error("本地文件夹已取消挂载")
        return safeRead("list", mount.mountId) { requireNotNull(access).list(mount, location) }
    }
    suspend fun listRaw(id: String): List<FileStat> {
        val location = requireNotNull(LocalLocation.of(id))
        val mount = findCached(id) ?: find(id) ?: error("本地文件夹已取消挂载")
        return safeRead("list-raw", mount.mountId) { requireNotNull(access).listRaw(mount, location) }
    }
    suspend fun resolve(id: String, subtitle: Boolean = false): String? {
        val location = LocalLocation.of(id) ?: return null
        val mount = find(id) ?: error("本地文件夹已取消挂载")
        val reader = requireNotNull(access) { "本机文件夹不可访问" }
        val op = if (subtitle) "resolve-subtitle" else "resolve-playback"
        return safeRead(op, mount.mountId) { if (subtitle) reader.subtitlePath(mount, location) else reader.playbackPath(mount, location) }
    }
    suspend fun probe(id: String): FileStat? {
        val location = LocalLocation.of(id) ?: return null
        val mount = find(id) ?: return null
        return safeRead("probe", mount.mountId) { access?.probe(mount, location) }
    }
    suspend fun readBytes(id: String, maxBytes: Int): Pair<ByteArray, Long>? {
        val location = LocalLocation.of(id) ?: return null
        val mount = find(id) ?: error("本地文件夹已取消挂载")
        val reader = requireNotNull(access) { "本机文件夹不可访问" }
        return safeRead("read-bytes", mount.mountId) { reader.readBytes(mount, location, maxBytes) }
    }
    suspend fun computeCid(id: String, size: Long): String? {
        if (size <= 0L) return null
        val location = LocalLocation.of(id)?.takeUnless { it.directory } ?: return null
        val mount = findCached(id) ?: find(id) ?: return null
        val reader = access ?: return null
        return safeRead("compute-cid", mount.mountId) { reader.computeCid(mount, location, size) }
    }
    suspend fun computeGcid(id: String, size: Long): String? {
        if (size <= 0L) return null
        val location = LocalLocation.of(id)?.takeUnless { it.directory } ?: return null
        val mount = findCached(id) ?: find(id) ?: return null
        val reader = access ?: return null
        return safeRead("compute-gcid", mount.mountId) { reader.computeGcid(mount, location, size) }
    }
    suspend fun createFolder(parentId: String, name: String): LocalLocation {
        val parent = LocalLocation.of(parentId)?.takeIf { it.directory }
            ?: throw LocalWriteException(dev.piko.shared.i18n.tr("目标本地目录无效", "Invalid local folder", "無効なローカルフォルダーです", "유효하지 않은 로컬 폴더입니다", "目標本機目錄無效"))
        val mount = findCached(parentId) ?: find(parentId) ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地文件夹已取消挂载", "Local folder is no longer mounted", "ローカルフォルダーのマウントが解除されました", "로컬 폴더 마운트가 해제되었습니다", "本機資料夾已取消掛載"))
        val writer = requireWritableAccess()
        val created = safeWrite("create-folder", mount.mountId) { writer.createFolder(mount, parent, name) }
        clearStaleRulesFor(created)
        changed(setOf(parent.id))
        return created
    }
    suspend fun rename(id: String, newName: String, notifyChange: Boolean = true): LocalLocation {
        val location = LocalLocation.of(id)
            ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地路径无效", "Invalid local path", "無効なローカルパスです", "유효하지 않은 로컬 경로입니다", "本機路徑無效"))
        if (location.segments.isEmpty()) {
            throw LocalWriteException(dev.piko.shared.i18n.tr("不能重命名本地挂载根目录", "Cannot rename a mounted local root folder", "マウントされたローカルルートフォルダーは名前変更できません", "마운트된 로컬 루트 폴더는 이름을 변경할 수 없습니다", "無法重新命名本機掛載根目錄"))
        }
        val mount = findCached(id) ?: find(id) ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地文件夹已取消挂载", "Local folder is no longer mounted", "ローカルフォルダーのマウントが解除されました", "로컬 폴더 마운트가 해제되었습니다", "本機資料夾已取消掛載"))
        val writer = requireWritableAccess()
        val renamed = safeWrite("rename", mount.mountId) { writer.rename(mount, location, newName) }
        recordDirRewrite(location, renamed)
        if (notifyChange) {
            val affected = buildSet {
                location.parent?.id?.let(::add)
                add(location.id)
                add(renamed.id)
            }
            changed(affected)
        }
        return renamed
    }
    suspend fun move(
        ids: List<String>,
        targetParentId: String,
        onMoved: (LocalLocation, LocalLocation) -> Unit = { _, _ -> },
    ): List<LocalLocation> {
        if (ids.isEmpty()) return emptyList()
        val targetParent = LocalLocation.of(targetParentId)?.takeIf { it.directory }
            ?: throw LocalWriteException(dev.piko.shared.i18n.tr("目标本地目录无效", "Invalid destination local folder", "移動先のローカルフォルダーが無効です", "대상 로컬 폴더가 유효하지 않습니다", "目標本機目錄無效"))
        val locations = ids.distinct().map { id ->
            val loc = LocalLocation.of(id)
                ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地路径无效", "Invalid local path", "無効なローカルパスです", "유효하지 않은 로컬 경로입니다", "本機路徑無效"))
            if (loc.segments.isEmpty()) {
                throw LocalWriteException(dev.piko.shared.i18n.tr("不能移动本地挂载根目录", "Cannot move a mounted local root folder", "マウントされたローカルルートフォルダーは移動できません", "마운트된 로컬 루트 폴더는 이동할 수 없습니다", "無法移動本機掛載根目錄"))
            }
            if (loc.mountId != targetParent.mountId) {
                throw LocalWriteException(dev.piko.shared.i18n.tr("仅支持在同一挂载目录内移动", "Files can only be moved within the same mounted folder", "同じマウントフォルダー内でのみ移動できます", "같은 마운트 폴더 내에서만 이동할 수 있습니다", "僅支援在同一掛載目錄內移動"))
            }
            loc
        }
        val mount = findCached(targetParentId) ?: find(targetParentId) ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地文件夹已取消挂载", "Local folder is no longer mounted", "ローカルフォルダーのマウントが解除されました", "로컬 폴더 마운트가 해제되었습니다", "本機資料夾已取消掛載"))
        val writer = requireWritableAccess()
        val affected = mutableSetOf(targetParent.id)
        locations.forEach { loc ->
            loc.parent?.id?.let(affected::add)
            affected.add(loc.id)
        }
        return try {
            safeWrite("move", mount.mountId) {
                writer.move(mount, locations, targetParent) { oldLoc, newLoc ->
                    recordDirRewrite(oldLoc, newLoc)
                    affected.add(newLoc.id)
                    onMoved(oldLoc, newLoc)
                }
            }
        } finally {
            changed(affected)
        }
    }
    suspend fun moveToTrash(ids: List<String>, onTrashedId: (String) -> Unit = {}) {
        if (ids.isEmpty()) return
        val locations = ids.distinct().map { id ->
            val loc = LocalLocation.of(id)
                ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地路径无效", "Invalid local path", "無効なローカルパスです", "유효하지 않은 로컬 경로입니다", "本機路徑無效"))
            if (loc.segments.isEmpty()) {
                throw LocalWriteException(dev.piko.shared.i18n.tr("不能删除本地挂载根目录，请使用取消挂载", "Cannot delete a mounted root folder. Unmount it instead", "マウントされたルートフォルダーは削除できません。マウント解除を使用してください", "마운트된 루트 폴더는 삭제할 수 없습니다. 마운트 해제를 사용해 주세요", "無法刪除本機掛載根目錄，請使用取消掛載"))
            }
            loc
        }
        val writer = requireWritableAccess()
        val byMount = locations.groupBy { it.mountId }
        val affected = mutableSetOf<String>()
        try {
            for ((mountId, group) in byMount) {
                val mount = findCached(group.first().id) ?: find(group.first().id) ?: throw LocalWriteException(dev.piko.shared.i18n.tr("本地文件夹已取消挂载", "Local folder is no longer mounted", "ローカルフォルダーのマウントが解除されました", "로컬 폴더 마운트가 해제되었습니다", "本機資料夾已取消掛載"))
                safeWrite("trash", mountId) {
                    writer.moveToTrash(mount, group) { trashedLoc ->
                        recordDirRemoved(trashedLoc)
                        trashedLoc.parent?.id?.let(affected::add)
                        affected.add(trashedLoc.id)
                        onTrashedId(trashedLoc.id)
                    }
                }
            }
        } finally {
            if (affected.isNotEmpty()) changed(affected)
        }
    }
    private fun requireWritableAccess(): LocalFileAccess {
        val current = access
        if (current == null || !current.supportsWrite) {
            throw LocalWriteException(dev.piko.shared.i18n.tr("当前平台本地挂载为只读", "Local mounts are read-only on this platform", "このプラットフォームのローカルマウントは読み取り専用です", "이 플랫폼에서는 로컬 마운트가 읽기 전용입니다", "目前平台的本機掛載為唯讀"))
        }
        return current
    }
    private suspend fun <T> safeWrite(op: String, mountId: String, write: suspend () -> T): T = try {
        write()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (known: LocalWriteException) {
        PikoLog.w(TAG, "Local mount $op rejected (mount=$mountId, reason=${known.message})")
        throw known
    } catch (err: Exception) {
        PikoLog.w(TAG, "Local mount $op failed (mount=$mountId, error=${err::class.simpleName})")
        throw LocalWriteException(dev.piko.shared.i18n.tr("操作本地文件失败，请检查文件权限或是否被占用", "Failed to modify local file. Check permissions or whether it is in use", "ローカルファイルの操作に失敗しました。権限や使用中かどうかを確認してください", "로컬 파일 작업에 실패했습니다. 권한 또는 사용 중인지 확인해 주세요", "操作本機檔案失敗，請檢查檔案權限或是否被佔用"))
    }
    /** 文件系统异常包含本机路径，跨出访问边界时只传递不含路径的可展示错误，诊断日志仅记录挂载槽位与异常类型。 */
    private suspend fun <T> safeRead(op: String, mountId: String, read: suspend () -> T): T = try {
        read()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (err: Exception) {
        PikoLog.w(TAG, "Local mount $op failed (mount=$mountId, error=${err::class.simpleName})")
        throw IllegalStateException(dev.piko.shared.i18n.tr("本机文件夹不可访问", "Local folder is unavailable", "ローカルフォルダーにアクセスできません", "로컬 폴더에 액세스할 수 없습니다", "本機資料夾無法存取"))
    }
    suspend fun pathTo(id: String): List<PikoPathBreadcrumb>? {
        val location = LocalLocation.of(id) ?: return null
        val mount = find(id) ?: return null
        return listOf(PikoPathBreadcrumb(mount.location.id, mount.fallbackName)) + location.segments.mapIndexed { i, name ->
            PikoPathBreadcrumb(LocalLocation(location.mountId, location.segments.take(i + 1)).id, name)
        }
    }
}
