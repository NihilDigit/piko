package dev.piko.shared.media.subtitle

import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.DriveService
import dev.piko.shared.data.DriveWriteAccess
import dev.piko.shared.data.LeasedFile
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFile
import dev.piko.shared.log.logFolder
import dev.piko.shared.media.player.ChineseSubtitleVariant
import dev.piko.shared.media.player.detectChineseSubtitleVariant
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.PikPakHash
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.io.Buffer

enum class SaveConflictStrategy {
    ReplaceExisting,
    SaveAsNew,
}

data class SaveConflictProbe(
    val parentId: String,
    val existingFileId: String?,
    val existingFileName: String?,
    val suggestedNewName: String,
)

sealed interface DriveSubtitleSaveResult {
    data class Saved(
        val newFileId: String,
        val fileName: String,
        val parentId: String,
        val replacedOldFileId: String?,
    ) : DriveSubtitleSaveResult

    data class SavedAsTempTrashFailed(
        val newFileId: String,
        val tempFileName: String,
        val oldFileId: String,
        val desiredName: String,
        val parentId: String,
        val cause: Throwable,
    ) : DriveSubtitleSaveResult

    data class SavedAsTempRenameFailed(
        val newFileId: String,
        val tempFileName: String,
        val desiredName: String,
        val parentId: String,
        val cause: Throwable,
    ) : DriveSubtitleSaveResult

    data class Failed(
        val message: String,
        val cause: Throwable? = null,
    ) : DriveSubtitleSaveResult
}

interface DriveSubtitleSaveGateway {
    suspend fun presentRealChildren(parentId: String): Result<List<FileStat>>
    suspend fun uploadBytes(parentId: String, name: String, bytes: ByteArray): Result<String>
    suspend fun trash(ids: List<String>): Result<Unit>
    suspend fun rename(fileId: String, name: String): Result<Unit>
    fun publish(change: DriveChange)
}

internal class WriteAccessSubtitleSaveGateway(
    private val access: DriveWriteAccess,
) : DriveSubtitleSaveGateway {
    override suspend fun presentRealChildren(parentId: String): Result<List<FileStat>> =
        access.presentRealChildren(parentId)

    override suspend fun uploadBytes(parentId: String, name: String, bytes: ByteArray): Result<String> =
        access.uploadBytes(parentId, name, bytes)

    override suspend fun trash(ids: List<String>): Result<Unit> =
        access.trash(ids, awaitCompletion = true)

    override suspend fun rename(fileId: String, name: String): Result<Unit> =
        access.rename(fileId, name)

    override fun publish(change: DriveChange) {
        access.publish(change)
    }
}

/**
 * 第二层网盘字幕持久化编排层：
 * - 复用 `DriveMutationExecutor.uploadBytes`（真实 GCID、秒传、重试、取消清理）；
 * - 负责只读/锁定目录检查、与 `BatchAnalyzer.attachByStem()` 一致的命名规范、
 *   实时同名冲突检测与「先上传临时名 -> 移旧版进回收站 -> 改名」安全替换事务。
 */
class DriveSubtitleSaver(
    private val gatewayProvider: (PikPakClient) -> DriveSubtitleSaveGateway,
) {
    constructor(driveService: DriveService) : this({ client ->
        WriteAccessSubtitleSaveGateway(driveService.writeAccessFor(client))
    })

    suspend fun probeConflict(
        client: PikPakClient,
        parentId: String,
        desiredFileName: String,
    ): Result<SaveConflictProbe> {
        val gateway = gatewayProvider(client)
        return probeConflict(gateway, parentId, desiredFileName)
    }

    suspend fun probeConflict(
        gateway: DriveSubtitleSaveGateway,
        parentId: String,
        desiredFileName: String,
    ): Result<SaveConflictProbe> {
        val cleanName = sanitizeFileName(desiredFileName)
        val children = gateway.presentRealChildren(parentId).getOrElse { return Result.failure(it) }
        val existingNames = children.mapTo(HashSet()) { it.name }
        val existingFile = children.firstOrNull {
            it.kind == FileKind.FILE && it.name.equals(cleanName, ignoreCase = true)
        }
        val suggestedNew = nextAvailableFileName(cleanName, existingNames)
        return Result.success(
            SaveConflictProbe(
                parentId = parentId,
                existingFileId = existingFile?.id,
                existingFileName = existingFile?.name,
                suggestedNewName = suggestedNew,
            ),
        )
    }

    suspend fun save(
        client: PikPakClient,
        videoFileId: String,
        videoFileName: String,
        parentId: String,
        desiredFileName: String,
        bakedBytes: ByteArray,
        conflictStrategy: SaveConflictStrategy,
        isTargetFolderLocked: Boolean = false,
    ): DriveSubtitleSaveResult = save(
        gateway = gatewayProvider(client),
        videoFileId = videoFileId,
        videoFileName = videoFileName,
        parentId = parentId,
        desiredFileName = desiredFileName,
        bakedBytes = bakedBytes,
        conflictStrategy = conflictStrategy,
        isTargetFolderLocked = isTargetFolderLocked,
    )

    suspend fun save(
        gateway: DriveSubtitleSaveGateway,
        videoFileId: String,
        videoFileName: String,
        parentId: String,
        desiredFileName: String,
        bakedBytes: ByteArray,
        conflictStrategy: SaveConflictStrategy,
        isTargetFolderLocked: Boolean = false,
        tempRandomSuffix: String? = null,
    ): DriveSubtitleSaveResult {
        if (!canSaveToDrive(videoFileId, parentId, isTargetFolderLocked)) {
            return DriveSubtitleSaveResult.Failed(
                tr(
                    "当前视频或所在目录为只读或锁定状态，无法存入网盘",
                    "Current video or folder is read-only or locked; cannot save to Drive",
                    "現在の動画またはフォルダーは読み取り専用またはロック中のため保存できません",
                    "현재 동영상 또는 폴더가 읽기 전용이거나 잠겨 있어 드라이브에 저장할 수 없습니다",
                    "目前影片或所在資料夾為唯讀或鎖定狀態，無法存入雲端",
                ),
            )
        }
        val targetName = sanitizeFileName(desiredFileName)
        if (targetName.isBlank()) {
            return DriveSubtitleSaveResult.Failed(
                tr("文件名不能为空", "File name cannot be empty", "ファイル名を入力してください", "파일 이름을 입력해 주세요", "檔案名稱不可為空"),
            )
        }

        val children = gateway.presentRealChildren(parentId).getOrElse { err ->
            if (err is CancellationException) throw err
            return DriveSubtitleSaveResult.Failed(
                err.message ?: tr("无法检查目录文件列表", "Unable to inspect folder contents", "フォルダー内容を確認できません", "폴더 목록을 확인할 수 없습니다", "無法檢查資料夾檔案清單"),
                err,
            )
        }
        val gcid = PikPakHash.fromSource(Buffer().apply { write(bakedBytes) }, bakedBytes.size.toLong())
        val conflict = children.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
        if (conflict == null || conflict.kind != FileKind.FILE || conflictStrategy == SaveConflictStrategy.SaveAsNew) {
            val finalName = if (conflict == null) {
                targetName
            } else {
                nextAvailableFileName(targetName, children.mapTo(HashSet()) { it.name })
            }
            val newId = gateway.uploadBytes(parentId, finalName, bakedBytes).getOrElse { err ->
                if (err is CancellationException) throw err
                return DriveSubtitleSaveResult.Failed(
                    err.message ?: tr("上传字幕失败", "Failed to upload subtitle", "字幕のアップロードに失敗しました", "자막 업로드 실패", "上傳字幕失敗"),
                    err,
                )
            }
            gateway.publish(
                DriveChange.Created(
                    parentId = parentId,
                    id = newId,
                    name = finalName,
                    isFolder = false,
                    stat = FileStat(
                        kind = FileKind.FILE,
                        id = newId,
                        parentId = parentId,
                        name = finalName,
                        size = bakedBytes.size.toString(),
                        hash = gcid,
                    ),
                ),
            )
            PikoLog.i(TAG, "Saved subtitle to drive: ${logFile(newId, finalName)} in ${logFolder(parentId)}")
            return DriveSubtitleSaveResult.Saved(
                newFileId = newId,
                fileName = finalName,
                parentId = parentId,
                replacedOldFileId = null,
            )
        }

        val videoStem = videoFileName.substringBeforeLast('.').ifBlank { videoFileName }
        val suffix = tempRandomSuffix ?: generateSuffix()
        val tempName = makeTempFileName(
            videoStem = videoStem,
            desiredName = targetName,
            randomSuffix = suffix,
        ).let { base -> nextAvailableFileName(base, children.mapTo(HashSet()) { it.name }) }

        val newId = gateway.uploadBytes(parentId, tempName, bakedBytes).getOrElse { err ->
            if (err is CancellationException) throw err
            return DriveSubtitleSaveResult.Failed(
                err.message ?: tr("上传字幕失败", "Failed to upload subtitle", "字幕のアップロードに失敗しました", "자막 업로드 실패", "上傳字幕失敗"),
                err,
            )
        }
        gateway.publish(
            DriveChange.Created(
                parentId = parentId,
                id = newId,
                name = tempName,
                isFolder = false,
                stat = FileStat(
                    kind = FileKind.FILE,
                    id = newId,
                    parentId = parentId,
                    name = tempName,
                    size = bakedBytes.size.toString(),
                    hash = gcid,
                ),
            ),
        )

        return completeReplaceTransaction(
            gateway = gateway,
            newFileId = newId,
            tempName = tempName,
            oldFileId = conflict.id,
            desiredName = targetName,
            parentId = parentId,
        )
    }

    suspend fun retryTrashAndRename(
        client: PikPakClient,
        newFileId: String,
        tempName: String,
        oldFileId: String,
        desiredName: String,
        parentId: String,
    ): DriveSubtitleSaveResult = completeReplaceTransaction(
        gateway = gatewayProvider(client),
        newFileId = newFileId,
        tempName = tempName,
        oldFileId = oldFileId,
        desiredName = desiredName,
        parentId = parentId,
    )

    suspend fun retryRename(
        client: PikPakClient,
        newFileId: String,
        tempName: String,
        desiredName: String,
        parentId: String,
        replacedOldFileId: String? = null,
    ): DriveSubtitleSaveResult = renameWithRetry(
        gateway = gatewayProvider(client),
        newFileId = newFileId,
        tempName = tempName,
        desiredName = desiredName,
        parentId = parentId,
        replacedOldFileId = replacedOldFileId,
    )

    internal suspend fun completeReplaceTransaction(
        gateway: DriveSubtitleSaveGateway,
        newFileId: String,
        tempName: String,
        oldFileId: String,
        desiredName: String,
        parentId: String,
    ): DriveSubtitleSaveResult {
        val trashResult = gateway.trash(listOf(oldFileId))
        if (trashResult.isFailure) {
            val err = trashResult.exceptionOrNull() ?: IllegalStateException("Trash failed")
            if (err is CancellationException) throw err
            PikoLog.w(TAG, "Uploaded temp subtitle ${logFile(newFileId, tempName)}, but failed to trash old ${logFile(oldFileId, desiredName)}", err)
            return DriveSubtitleSaveResult.SavedAsTempTrashFailed(
                newFileId = newFileId,
                tempFileName = tempName,
                oldFileId = oldFileId,
                desiredName = desiredName,
                parentId = parentId,
                cause = err,
            )
        }
        gateway.publish(DriveChange.Trashed(listOf(oldFileId), setOf(parentId)))
        return renameWithRetry(
            gateway = gateway,
            newFileId = newFileId,
            tempName = tempName,
            desiredName = desiredName,
            parentId = parentId,
            replacedOldFileId = oldFileId,
        )
    }

    internal suspend fun renameWithRetry(
        gateway: DriveSubtitleSaveGateway,
        newFileId: String,
        tempName: String,
        desiredName: String,
        parentId: String,
        replacedOldFileId: String?,
    ): DriveSubtitleSaveResult {
        var lastError: Throwable? = null
        for (attempt in 0 until RENAME_ATTEMPTS) {
            val res = gateway.rename(newFileId, desiredName)
            if (res.isSuccess) {
                gateway.publish(DriveChange.Renamed(newFileId, desiredName, parentId))
                PikoLog.i(TAG, "Replaced drive subtitle safely: ${logFile(newFileId, desiredName)} in ${logFolder(parentId)}")
                return DriveSubtitleSaveResult.Saved(
                    newFileId = newFileId,
                    fileName = desiredName,
                    parentId = parentId,
                    replacedOldFileId = replacedOldFileId,
                )
            }
            val err = res.exceptionOrNull() ?: IllegalStateException("Rename failed")
            if (err is CancellationException) throw err
            lastError = err
            if (attempt < RENAME_ATTEMPTS - 1) {
                delay(RENAME_RETRY_DELAYS_MS[attempt])
            }
        }
        val finalErr = lastError ?: IllegalStateException("Rename failed")
        PikoLog.w(TAG, "Old subtitle trashed, but rename of ${logFile(newFileId, tempName)} failed after retries", finalErr)
        return DriveSubtitleSaveResult.SavedAsTempRenameFailed(
            newFileId = newFileId,
            tempFileName = tempName,
            desiredName = desiredName,
            parentId = parentId,
            cause = finalErr,
        )
    }

    companion object {
        private const val TAG = "DriveSubtitleSaver"
        private const val RENAME_ATTEMPTS = 3
        private val RENAME_RETRY_DELAYS_MS = longArrayOf(200L, 600L)
        private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|]""")
        private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F]""")

        fun canSaveToDrive(
            videoFileId: String,
            parentId: String?,
            isTargetFolderLocked: Boolean = false,
        ): Boolean {
            if (videoFileId.isBlank() || parentId == null) return false
            if (LocalLocation.isLocal(videoFileId) || LeasedFile.isLeased(videoFileId)) return false
            if (!isDriveFolderId(parentId)) return false
            if (isTargetFolderLocked) return false
            return true
        }

        fun suggestedFileName(
            videoFileName: String,
            origin: SubtitleOrigin,
            originalSubtitleName: String,
            detectedLanguage: String?,
            format: SubtitleFormat,
        ): String {
            if (origin is SubtitleOrigin.Drive && originalSubtitleName.isNotBlank()) {
                return sanitizeFileName(originalSubtitleName)
            }
            val stem = sanitizeFileName(videoFileName.substringBeforeLast('.').ifBlank { videoFileName }).ifBlank { "subtitle" }
            val ext = originalSubtitleName.substringAfterLast('.', "").lowercase()
                .takeIf { it in setOf("srt", "vtt", "ass", "ssa") }
                ?: format.extension
            val langTag = normalizedLanguageTag(detectedLanguage, originalSubtitleName)
            return if (langTag != null) "$stem.$langTag.$ext" else "$stem.$ext"
        }

        fun nextAvailableFileName(desiredName: String, existingNames: Set<String>): String {
            if (existingNames.none { it.equals(desiredName, ignoreCase = true) }) {
                return desiredName
            }
            val dot = desiredName.lastIndexOf('.')
            val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
            val ext = if (dot > 0) desiredName.substring(dot) else ""
            var index = 2
            while (true) {
                val candidate = "$stem.$index$ext"
                if (existingNames.none { it.equals(candidate, ignoreCase = true) }) {
                    return candidate
                }
                index++
            }
        }

        fun makeTempFileName(
            videoStem: String,
            desiredName: String,
            randomSuffix: String = generateSuffix(),
        ): String {
            val dot = desiredName.lastIndexOf('.')
            val ext = if (dot > 0) desiredName.substring(dot) else ".srt"
            val rawStem = sanitizeFileName(videoStem).ifBlank { "subtitle" }
            val desiredStem = if (dot > 0) desiredName.substring(0, dot) else desiredName
            val prefix = if (desiredStem.startsWith(rawStem, ignoreCase = true)) {
                desiredStem
            } else {
                rawStem
            }
            return "$prefix.piko-tmp-$randomSuffix$ext"
        }

        private fun normalizedLanguageTag(detectedLanguage: String?, fileName: String): String? {
            val raw = detectedLanguage?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (raw != null) {
                return when (raw) {
                    "chs", "zh-hans", "zh-cn", "sc", "gb", "chi" -> {
                        if (raw == "chi") {
                            when (detectChineseSubtitleVariant(raw, fileName)) {
                                ChineseSubtitleVariant.Traditional -> "cht"
                                ChineseSubtitleVariant.Simplified -> "chs"
                                else -> "chi"
                            }
                        } else {
                            "chs"
                        }
                    }
                    "cht", "zh-hant", "zh-tw", "zh-hk", "tc", "big5" -> "cht"
                    "jpn", "ja", "jp" -> "jpn"
                    "eng", "en" -> "eng"
                    "kor", "ko", "kr" -> "kor"
                    else -> raw.takeIf { it.length in 2..6 && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' } }
                }
            }
            return when (detectChineseSubtitleVariant(null, fileName)) {
                ChineseSubtitleVariant.Simplified -> "chs"
                ChineseSubtitleVariant.Traditional -> "cht"
                else -> null
            }
        }

        private fun sanitizeFileName(name: String): String =
            name.trim().replace(INVALID_FILENAME_CHARS, "_").replace(CONTROL_CHARS_REGEX, "")

        private fun generateSuffix(): String {
            val value = Random.nextInt(100_000, 999_999)
            return value.toString()
        }
    }
}
