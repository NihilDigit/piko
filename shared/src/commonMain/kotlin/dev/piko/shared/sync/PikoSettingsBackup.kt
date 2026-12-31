package dev.piko.shared.sync

import dev.piko.data.auth.AppLanguage
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.media.subtitle.OnlineSubtitlePrefs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** JSON backup for user preferences. Credentials, task data, account records, and local paths are deliberately excluded. */
object PikoSettingsBackup {
    private const val FORMAT = "piko-settings-backup"
    private const val VERSION = 1

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val adapters: List<BackupSetting> by lazy {
        val synchronized = SyncedSettings
            .filterNot { it.isAccountScoped || it.key == "themeMode" }
            .map { setting ->
                BackupSetting(
                    key = setting.key,
                    read = setting.read,
                    write = setting.write,
                )
            }

        synchronized + listOf(
            BackupSetting(
                key = "themeMode",
                read = { it.themeModeFlow.map { mode -> mode?.uppercase() ?: "SYSTEM" } },
                write = { prefs, mode ->
                    if (mode in setOf("SYSTEM", "LIGHT", "DARK")) prefs.setThemeMode(mode)
                },
                valid = { it in setOf("SYSTEM", "LIGHT", "DARK") },
            ),
            string("appLanguage", { it.appLanguageFlow.map { language -> language.tag } }, { raw -> setAppLanguage(AppLanguage.fromStorage(raw)) }),
            bool("einkMode", { it.einkModeFlow }, { setEinkMode(it) }),
            bool("spoilerBlur", { it.spoilerBlurFlow }, { setSpoilerBlurEnabled(it) }),
            bool("settingsSync", { it.settingsSyncFlow }, { setSettingsSyncEnabled(it) }),
            bool("autoDeleteTrashedItems", { it.autoDeleteTrashedItemsFlow }, { setAutoDeleteTrashedItems(it) }),
            bool("showMoveToTrashBesideStar", { it.showMoveToTrashBesideStarFlow }, { setShowMoveToTrashBesideStar(it) }),
            bool("showCloudDownloadRemainingInAddLink", { it.showCloudDownloadRemainingInAddLinkFlow }, { setShowCloudDownloadRemainingInAddLink(it) }),
            bool("showStorageUsagePieInAccountMenu", { it.showStorageUsagePieInAccountMenuFlow }, { setShowStorageUsagePieInAccountMenu(it) }),
            string("driveActionMenuCustomization", { it.driveActionMenuCustomizationFlow }, { setDriveActionMenuCustomization(it) }),
            bool("autoDetectClipboardLinks", { it.autoDetectClipboardLinksFlow }, { setAutoDetectClipboardLinks(it) }),
            BackupSetting(
                key = "motionPreference",
                read = { it.motionPreferenceFlow.map { style -> style.orEmpty() } },
                write = { prefs, raw -> prefs.setMotionPreference(raw.ifBlank { null }) },
            ),
            bool("predictiveBack", { it.predictiveBackFlow }, { setPredictiveBack(it) }),
            int("maxConcurrentDownloads", { it.maxConcurrentDownloadsFlow }, { setMaxConcurrentDownloads(it) }, 1..8),
            bool("hardwareDecoding", { it.hardwareDecodingFlow }, { setHardwareDecoding(it) }),
            int("playbackMaxHeight", { it.playbackMaxHeightFlow }, { setPlaybackMaxHeight(it) }, setOf(-1, 0, 480, 720, 1080)),
            BackupSetting(
                key = "downloadMaxHeight",
                read = { it.downloadMaxHeightFlow.map { height -> height?.toString() ?: "default" } },
                write = { prefs, raw ->
                    if (raw == "default") prefs.setDownloadMaxHeight(null)
                    else raw.toIntOrNull()?.takeIf { it in setOf(0, 480, 720, 1080) }?.let { prefs.setDownloadMaxHeight(it) }
                },
                valid = { raw -> raw == "default" || raw.toIntOrNull()?.let { it in setOf(0, 480, 720, 1080) } == true },
            ),
            bool("sidebarCollapsed", { it.sidebarCollapsedFlow }, { setSidebarCollapsed(it) }),
            bool("showExtensions", { it.showExtensionsFlow }, { setShowExtensions(it) }),
            bool("askDownloadLocation", { it.askDownloadLocationFlow }, { setAskDownloadLocation(it) }),
            long("cacheMaxBytes", { it.cacheMaxBytesFlow }, { setCacheMaxBytes(it) }, 0L..Long.MAX_VALUE),
            int("cacheMaxAgeDays", { it.cacheMaxAgeDaysFlow }, { setCacheMaxAgeDays(it) }, 0..3650),
            bool("playbackCacheEnabled", { it.playbackCacheEnabledFlow }, { setPlaybackCacheEnabled(it) }),
            string(
                "onlineSubtitlePrefs",
                { it.onlineSubtitlePrefsFlow.map(OnlineSubtitlePrefs::encode) },
                { setOnlineSubtitlePrefs(OnlineSubtitlePrefs.decode(it)) },
            ),
            bool("folderMapOpen", { it.folderMapOpenFlow }, { setFolderMapOpen(it) }),
            bool("folderMapPinned", { it.folderMapPinnedFlow }, { setFolderMapPinned(it) }),
            string("vaultArchiveOptions", { it.vaultArchiveOptionsFlow }, { saveVaultArchiveOptions(it) }),
            BackupSetting(
                key = "clipVolume",
                read = { it.clipVolumeFlow.map(Float::toString) },
                write = { prefs, raw ->
                    raw.toFloatOrNull()?.takeIf { it.isFinite() }?.let { volume ->
                        prefs.setClipAudio(volume, prefs.clipMutedFlow.first())
                    }
                },
                valid = { it.toFloatOrNull()?.let { volume -> volume.isFinite() } == true },
            ),
            bool("clipMuted", { it.clipMutedFlow }, { muted -> setClipAudio(clipVolumeFlow.first(), muted) }),
        ) + listOf("LIST", "POSTER").map { view ->
            string(
                key = "driveTileSize.$view",
                read = { it.driveTileSizeFlow(view) },
                write = { raw -> setDriveTileSize(view, raw) },
                valid = { it.length <= 32 },
            )
        }
    }

    /** Create the backup text from the current preferences. */
    suspend fun encode(preferences: PikoUserPreferences): String {
        val values = linkedMapOf<String, String>()
        adapters.forEach { setting ->
            values[setting.key] = setting.read(preferences).first()
        }
        return json.encodeToString(Document.serializer(), Document(FORMAT, VERSION, values))
    }

    /** Parse and validate the whole document before any preference is changed. */
    fun parse(text: String): ParsedPikoSettingsBackup {
        require(text.length <= MAX_BACKUP_CHARS) { "Settings backup is too large" }
        val document = json.decodeFromString(Document.serializer(), text)
        require(document.format == FORMAT) { "This is not a Piko settings backup" }
        require(document.version in 1..VERSION) { "This settings backup uses a newer format" }
        val supported = adapters.associateBy(BackupSetting::key)
        val values = document.values.filter { (key, value) -> supported[key]?.valid?.invoke(value) == true }
        require(values.isNotEmpty()) { "No supported settings were found in this backup" }
        return ParsedPikoSettingsBackup(values)
    }

    private data class BackupSetting(
        val key: String,
        val read: (PikoUserPreferences) -> Flow<String>,
        val write: suspend (PikoUserPreferences, String) -> Unit,
        val valid: (String) -> Boolean = { true },
    )

    class ParsedPikoSettingsBackup internal constructor(
        private val values: Map<String, String>,
    ) {
        val settingCount: Int get() = values.size

        /** Apply all recognized values in a stable order. Unknown keys from later versions are ignored. */
        suspend fun apply(preferences: PikoUserPreferences): Int {
            var applied = 0
            val supported = PikoSettingsBackup.adapters.associateBy(BackupSetting::key)
            values.forEach { (key, value) ->
                supported[key]?.write?.invoke(preferences, value)
                applied++
            }
            return applied
        }
    }

    private fun bool(
        key: String,
        read: (PikoUserPreferences) -> Flow<Boolean>,
        write: suspend PikoUserPreferences.(Boolean) -> Unit,
    ) = BackupSetting(
        key = key,
        read = { prefs -> read(prefs).map(Boolean::toString) },
        write = { prefs, raw -> raw.toBooleanStrictOrNull()?.let { prefs.write(it) } },
        valid = { it.toBooleanStrictOrNull() != null },
    )

    private fun int(
        key: String,
        read: (PikoUserPreferences) -> Flow<Int>,
        write: suspend PikoUserPreferences.(Int) -> Unit,
        allowed: IntRange,
    ) = BackupSetting(
        key = key,
        read = { prefs -> read(prefs).map(Int::toString) },
        write = { prefs, raw -> raw.toIntOrNull()?.takeIf(allowed::contains)?.let { prefs.write(it) } },
        valid = { it.toIntOrNull()?.let(allowed::contains) == true },
    )

    private fun int(
        key: String,
        read: (PikoUserPreferences) -> Flow<Int>,
        write: suspend PikoUserPreferences.(Int) -> Unit,
        allowed: Set<Int>,
    ) = BackupSetting(
        key = key,
        read = { prefs -> read(prefs).map(Int::toString) },
        write = { prefs, raw -> raw.toIntOrNull()?.takeIf(allowed::contains)?.let { prefs.write(it) } },
        valid = { it.toIntOrNull()?.let(allowed::contains) == true },
    )

    private fun long(
        key: String,
        read: (PikoUserPreferences) -> Flow<Long>,
        write: suspend PikoUserPreferences.(Long) -> Unit,
        allowed: LongRange,
    ) = BackupSetting(
        key = key,
        read = { prefs -> read(prefs).map(Long::toString) },
        write = { prefs, raw -> raw.toLongOrNull()?.takeIf(allowed::contains)?.let { prefs.write(it) } },
        valid = { it.toLongOrNull()?.let(allowed::contains) == true },
    )

    private fun string(
        key: String,
        read: (PikoUserPreferences) -> Flow<String>,
        write: suspend PikoUserPreferences.(String) -> Unit,
        valid: (String) -> Boolean = { true },
    ) = BackupSetting(
        key = key,
        read = read,
        write = { prefs, raw -> prefs.write(raw) },
        valid = valid,
    )

    @Serializable
    private data class Document(
        val format: String,
        val version: Int,
        val values: Map<String, String>,
    )

    private const val MAX_BACKUP_CHARS = 2_000_000
}
