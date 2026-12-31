package dev.piko.shared.preferences

import dev.piko.data.auth.AppLanguage
import dev.piko.data.auth.CachePolicyDefaults
import dev.piko.data.auth.DownloadConcurrencyDefaults
import dev.piko.data.auth.PikoPreferencesSnapshot
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.data.auth.PlayerGestureDefaults
import dev.piko.data.auth.SidePanelPrefs
import dev.piko.data.auth.SnailMode
import dev.piko.data.auth.accountPreferenceKey
import dev.piko.shared.auth.SecretVault
import dev.piko.shared.data.DriveAppearancePrefs
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.player.PlayerLayoutPrefs
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.media.player.decodePlayerLayoutPrefs
import dev.piko.shared.media.player.encodePlayerLayoutPrefs
import dev.piko.shared.media.subtitle.OnlineSubtitlePrefs
import dev.piko.shared.net.ProxySetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Shared write-through preferences backed by platform [PreferenceSettings].
 * Secrets never enter plaintext settings; [openSecrets] is opened lazily on an IO dispatcher.
 * Persistence keys and defaults also remain compatible with existing desktop installations.
 */
class StoredPikoPreferences(
    private val settings: PreferenceSettings,
    openSecrets: () -> SecretVault,
) : PikoUserPreferences {
    private val secrets by lazy(openSecrets)
    private val secretsLock = Mutex()

    private val language = MutableStateFlow(AppLanguage.fromStorage(settings.get("ui.language")))
    override val appLanguageFlow: Flow<AppLanguage> = language.asStateFlow()
    override suspend fun setAppLanguage(language: AppLanguage) {
        settings.set("ui.language", language.tag)
        this.language.value = language
    }

    private val clipAutoExtend = MutableStateFlow(settings.get("player.clipAutoExtend", "true").toBoolean())
    override val clipAutoExtendFlow: Flow<Boolean> = clipAutoExtend.asStateFlow()
    override suspend fun setClipAutoExtend(enabled: Boolean) {
        settings.set("player.clipAutoExtend", enabled.toString())
        clipAutoExtend.value = enabled
    }

    private val clipVolume = MutableStateFlow(
        settings.get(KEY_CLIP_VOLUME).toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f,
    )
    private val clipMuted = MutableStateFlow(settings.get(KEY_CLIP_MUTED) == "true")
    override val clipVolumeFlow: Flow<Float> = clipVolume.asStateFlow()
    override val clipMutedFlow: Flow<Boolean> = clipMuted.asStateFlow()
    override suspend fun setClipAudio(volume: Float, muted: Boolean) {
        val clamped = if (volume.isFinite()) volume.coerceIn(0f, 1f) else 1f
        settings.set(KEY_CLIP_VOLUME, clamped.toString())
        settings.set(KEY_CLIP_MUTED, muted.toString())
        clipVolume.value = clamped
        clipMuted.value = muted
    }

    private val playerLayout = MutableStateFlow(decodePlayerLayoutPrefs(settings.get(KEY_PLAYER_LAYOUT)))
    override val playerLayoutPrefsFlow: Flow<PlayerLayoutPrefs> = playerLayout.asStateFlow()
    override suspend fun setPlayerLayoutPrefs(prefs: PlayerLayoutPrefs) {
        val sanitized = prefs.sanitize()
        settings.set(KEY_PLAYER_LAYOUT, encodePlayerLayoutPrefs(sanitized))
        playerLayout.value = sanitized
    }

    private val subtitleStyle = MutableStateFlow(SubtitleStylePrefs.decodeJson(settings.get(KEY_SUBTITLE_STYLE)))
    override val subtitleStylePrefsFlow: Flow<SubtitleStylePrefs> = subtitleStyle.asStateFlow()
    override suspend fun setSubtitleStylePrefs(prefs: SubtitleStylePrefs) {
        val sanitized = prefs.sanitize()
        settings.set(KEY_SUBTITLE_STYLE, sanitized.encodeJson())
        subtitleStyle.value = sanitized
    }

    private val onlineSubtitlePrefs = MutableStateFlow(OnlineSubtitlePrefs.decode(settings.get(KEY_ONLINE_SUBTITLE_PREFS)))
    override val onlineSubtitlePrefsFlow: Flow<OnlineSubtitlePrefs> = onlineSubtitlePrefs.asStateFlow()
    override suspend fun setOnlineSubtitlePrefs(prefs: OnlineSubtitlePrefs) {
        val sanitized = prefs.sanitize()
        settings.set(KEY_ONLINE_SUBTITLE_PREFS, sanitized.encode())
        onlineSubtitlePrefs.value = sanitized
    }

    private val driveAppearance = MutableStateFlow(DriveAppearancePrefs.decodeJson(settings.get(KEY_DRIVE_APPEARANCE)))
    override val driveAppearancePrefsFlow: Flow<DriveAppearancePrefs> = driveAppearance.asStateFlow()
    override suspend fun setDriveAppearancePrefs(prefs: DriveAppearancePrefs) {
        settings.set(KEY_DRIVE_APPEARANCE, prefs.encodeJson())
        driveAppearance.value = prefs
    }

    private val skipFeedExitConfirm = MutableStateFlow(settings.get(KEY_SKIP_FEED_EXIT_CONFIRM) == "true")
    override val skipFeedExitConfirmFlow: Flow<Boolean> = skipFeedExitConfirm.asStateFlow()
    override suspend fun setSkipFeedExitConfirm(skip: Boolean) {
        settings.set(KEY_SKIP_FEED_EXIT_CONFIRM, skip.toString())
        skipFeedExitConfirm.value = skip
    }

    private val cacheMaxBytes = MutableStateFlow(
        settings.get(KEY_CACHE_MAX_BYTES).toLongOrNull()?.coerceAtLeast(0L) ?: CachePolicyDefaults.DEFAULT_MAX_BYTES,
    )
    override val cacheMaxBytesFlow: Flow<Long> = cacheMaxBytes.asStateFlow()
    override suspend fun setCacheMaxBytes(bytes: Long) {
        val clamped = bytes.coerceAtLeast(0L)
        settings.set(KEY_CACHE_MAX_BYTES, clamped.toString())
        cacheMaxBytes.value = clamped
    }

    private val cacheMaxAgeDays = MutableStateFlow(
        settings.get(KEY_CACHE_MAX_AGE_DAYS).toIntOrNull()?.coerceAtLeast(0) ?: CachePolicyDefaults.DEFAULT_MAX_AGE_DAYS,
    )
    override val cacheMaxAgeDaysFlow: Flow<Int> = cacheMaxAgeDays.asStateFlow()
    override suspend fun setCacheMaxAgeDays(days: Int) {
        val clamped = days.coerceAtLeast(0)
        settings.set(KEY_CACHE_MAX_AGE_DAYS, clamped.toString())
        cacheMaxAgeDays.value = clamped
    }

    private val playbackCacheEnabled = MutableStateFlow(settings.get(KEY_PLAYBACK_CACHE_ENABLED, "true") != "false")
    override val playbackCacheEnabledFlow: Flow<Boolean> = playbackCacheEnabled.asStateFlow()
    override suspend fun setPlaybackCacheEnabled(enabled: Boolean) {
        settings.set(KEY_PLAYBACK_CACHE_ENABLED, enabled.toString())
        playbackCacheEnabled.value = enabled
    }

    private val resumePlaybackEnabled = MutableStateFlow(settings.get(KEY_RESUME_PLAYBACK_ENABLED, "true") != "false")
    override val resumePlaybackEnabledFlow: Flow<Boolean> = resumePlaybackEnabled.asStateFlow()
    override suspend fun setResumePlaybackEnabled(enabled: Boolean) {
        settings.set(KEY_RESUME_PLAYBACK_ENABLED, enabled.toString())
        resumePlaybackEnabled.value = enabled
    }

    private val driveSortOrder = MutableStateFlow(settings.get("drive.sortOrder", "TIME_DESC").ifBlank { "TIME_DESC" })
    override val driveSortOrderFlow: Flow<String> = driveSortOrder.asStateFlow()
    override suspend fun setDriveSortOrder(order: String) {
        val value = order.ifBlank { "TIME_DESC" }
        settings.set("drive.sortOrder", value)
        driveSortOrder.value = value
    }

    private val aiSubtitleLanguage = MutableStateFlow(settings.get("player.aiSubtitleLanguage"))
    override val aiSubtitleLanguageFlow: Flow<String> = aiSubtitleLanguage.asStateFlow()
    override suspend fun setAiSubtitleLanguage(language: String) {
        settings.set("player.aiSubtitleLanguage", language)
        aiSubtitleLanguage.value = language
    }

    private val aiSubtitleOnDemand = MutableStateFlow(settings.get("player.aiSubtitleOnDemand", "true").toBooleanStrictOrNull() ?: true)
    override val aiSubtitleOnDemandFlow: Flow<Boolean> = aiSubtitleOnDemand.asStateFlow()
    override suspend fun setAiSubtitleOnDemand(enabled: Boolean) {
        settings.set("player.aiSubtitleOnDemand", enabled.toString())
        aiSubtitleOnDemand.value = enabled
    }

    private val aiSubtitleSavedSeconds = MutableStateFlow(settings.get("player.aiSubtitleSavedSeconds", "0").toLongOrNull()?.coerceAtLeast(0L) ?: 0L)
    override val aiSubtitleSavedSecondsFlow: Flow<Long> = aiSubtitleSavedSeconds.asStateFlow()
    override suspend fun addAiSubtitleSavedSeconds(deltaSeconds: Long) {
        if (deltaSeconds <= 0L) return
        val next = aiSubtitleSavedSeconds.value + deltaSeconds
        settings.set("player.aiSubtitleSavedSeconds", next.toString())
        aiSubtitleSavedSeconds.value = next
    }

    private val perFolderSort = MutableStateFlow(settings.get("drive.perFolderSort") == "true")
    override val perFolderSortFlow: Flow<Boolean> = perFolderSort.asStateFlow()
    override suspend fun setPerFolderSort(enabled: Boolean) {
        settings.set("drive.perFolderSort", enabled.toString())
        perFolderSort.value = enabled
    }

    private val folderSortOrders = MutableStateFlow(settings.get("drive.folderSortOrders"))
    override val folderSortOrdersFlow: Flow<String> = folderSortOrders.asStateFlow()
    override suspend fun saveFolderSortOrders(serialized: String) {
        settings.set("drive.folderSortOrders", serialized)
        folderSortOrders.value = serialized
    }

    private val galleryShowImages = MutableStateFlow(settings.get("drive.galleryShowImages", "true").toBoolean())
    override val galleryShowImagesFlow: Flow<Boolean> = galleryShowImages.asStateFlow()
    override suspend fun setGalleryShowImages(show: Boolean) {
        settings.set("drive.galleryShowImages", show.toString())
        galleryShowImages.value = show
    }

    private val localMounts = MutableStateFlow(settings.get("drive.localMounts"))
    override val localMountsFlow: Flow<String> = localMounts.asStateFlow()
    override suspend fun saveLocalMounts(serialized: String) {
        settings.set("drive.localMounts", serialized)
        localMounts.value = serialized
    }

    private val spoiler = MutableStateFlow(settings.get(KEY_SPOILER, "false").toBoolean())
    private val autoCheckUpdates = MutableStateFlow(settings.get(KEY_AUTO_CHECK_UPDATES, "true").toBoolean())
    private val autoDetectClipboardLinks = MutableStateFlow(settings.get("ui.autoDetectClipboardLinks") == "true")
    private val reduceMotion = MutableStateFlow(
        settings.get(KEY_MOTION_PREFERENCE).equals("Reduced", ignoreCase = true) ||
            (settings.get(KEY_MOTION_PREFERENCE).isEmpty() && settings.get(KEY_REDUCE_MOTION) == "true"),
    )
    private val motionPreference = MutableStateFlow(
        settings.get(KEY_MOTION_PREFERENCE).ifEmpty {
            if (settings.get(KEY_REDUCE_MOTION) == "true") "Reduced" else null
        },
    )
    private val predictiveBack = MutableStateFlow(settings.get(KEY_PREDICTIVE_BACK, "true") != "false")
    private val maxConcurrentDownloads = MutableStateFlow(
        DownloadConcurrencyDefaults.sanitize(settings.get(KEY_MAX_CONCURRENT_DOWNLOADS).toIntOrNull()),
    )
    private val hardwareDecoding = MutableStateFlow(settings.get(KEY_HARDWARE_DECODING, "true").toBoolean())
    private val playbackMaxHeight = MutableStateFlow(
        settings.get(KEY_PLAYBACK_MAX_HEIGHT).toIntOrNull() ?: PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT,
    )
    private val downloadMaxHeight = MutableStateFlow(settings.get(KEY_DOWNLOAD_MAX_HEIGHT).toIntOrNull())
    private val playerSeekStepSeconds = MutableStateFlow(
        settings.get(KEY_PLAYER_SEEK_STEP_SECONDS).toIntOrNull() ?: PlayerGestureDefaults.SEEK_STEP_SECONDS,
    )
    private val playerBoostSpeed = MutableStateFlow(
        settings.get(KEY_PLAYER_BOOST_SPEED).toFloatOrNull() ?: PlayerGestureDefaults.BOOST_SPEED,
    )
    private val folderMapOpen = MutableStateFlow(settings.get(KEY_FOLDER_MAP_OPEN) == "true")
    private val folderMapPinned = MutableStateFlow(settings.get(KEY_FOLDER_MAP_PINNED) == "true")
    private val heuristic = MutableStateFlow(settings.get(KEY_HEURISTIC, "true").toBoolean())
    private val nameParsing = MutableStateFlow(settings.get(KEY_NAME_PARSING, "true").toBoolean())
    private val bundleSubtitles = MutableStateFlow(settings.get(KEY_BUNDLE_SUBTITLES, "true").toBoolean())
    private val autoCleanNames = MutableStateFlow(settings.get(KEY_AUTO_CLEAN_NAMES, "false").toBoolean())
    private val autoDeleteTrashedItems = MutableStateFlow(settings.get(KEY_AUTO_DELETE_TRASHED_ITEMS) == "true")
    private val showMoveToTrashBesideStar = MutableStateFlow(settings.get(KEY_SHOW_MOVE_TO_TRASH_BESIDE_STAR) == "true")
    private val showCloudDownloadRemainingInAddLink = MutableStateFlow(settings.get(KEY_SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK, "true").toBoolean())
    private val showStorageUsagePieInAccountMenu = MutableStateFlow(settings.get(KEY_SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU, "true").toBoolean())
    private val driveActionMenuCustomization = MutableStateFlow(settings.get(KEY_DRIVE_ACTION_MENU_CUSTOMIZATION))
    private val settingsSync = MutableStateFlow(settings.get(KEY_SETTINGS_SYNC, "true").toBoolean())
    private val syncPlayHistory = MutableStateFlow(settings.get(KEY_SYNC_PLAY_HISTORY, "true").toBoolean())
    private val themeMode = MutableStateFlow(settings.get(KEY_THEME_MODE).ifEmpty { null })
    // 兼容旧版将水墨屏存成 themeSeed == "EINK" 的本机配置：平滑迁至设备本地开关 ui.einkMode，不再污染同步主题色
    private val rawThemeSeed = settings.get(KEY_THEME_SEED).ifEmpty { null }
    private val legacyEinkSeed = rawThemeSeed.equals("EINK", ignoreCase = true)
    private val themeSeed = MutableStateFlow(rawThemeSeed.takeUnless { it.equals("EINK", ignoreCase = true) })
    private val pureBlack = MutableStateFlow(settings.get(KEY_PURE_BLACK) == "true")
    private val einkMode = MutableStateFlow(
        when (val stored = settings.get(KEY_EINK_MODE)) {
            "" -> legacyEinkSeed
            else -> stored == "true"
        },
    ).also {
        if (legacyEinkSeed) {
            if (settings.get(KEY_EINK_MODE).isEmpty()) settings.set(KEY_EINK_MODE, "true")
            settings.set(KEY_THEME_SEED, "")
        }
    }
    // 旧版只存了是否海报墙，没有新键时由它换算
    private val driveViewMode = MutableStateFlow(
        // 没选过时是海报墙，与 Android 相同；旧版只存了是否网格，明确关掉过的仍是列表
        settings.get(KEY_DRIVE_VIEW_MODE).ifEmpty { if (settings.get(KEY_GRID_VIEW, "true").toBoolean()) "POSTER" else "LIST" },
    )
    private val sidebarCollapsed = MutableStateFlow(settings.get(KEY_SIDEBAR_COLLAPSED) == "true")
    private val showExtensions = MutableStateFlow(settings.get(KEY_SHOW_EXTENSIONS, "true").toBoolean())
    private val clipPanel = MutableStateFlow(
        SidePanelPrefs(
            open = settings.get(KEY_CLIP_PANEL_OPEN, "false").toBoolean(),
            widthDp = settings.get(KEY_CLIP_PANEL_WIDTH).toFloatOrNull(),
        ),
    )
    private val pikpakDomain = MutableStateFlow(settings.get(KEY_PIKPAK_DOMAIN))
    private val snailMode = MutableStateFlow(
        SnailMode(
            enabled = settings.get(KEY_SNAIL_ENABLED, "false").toBoolean(),
            downloadKiBps = settings.get(KEY_SNAIL_DOWNLOAD).toIntOrNull() ?: SnailMode.DEFAULT_DOWNLOAD_KIBPS,
            uploadKiBps = settings.get(KEY_SNAIL_UPLOAD).toIntOrNull() ?: SnailMode.DEFAULT_UPLOAD_KIBPS,
        ),
    )
    private val recentMoveTargets = MutableStateFlow(settings.get(KEY_RECENT_MOVE_TARGETS))
    private val pinnedFolders = MutableStateFlow(settings.get(KEY_PINNED_FOLDERS))
    private val foldersFirst = MutableStateFlow(settings.get(KEY_FOLDERS_FIRST, "true").toBoolean())
    private val batchRename = MutableStateFlow(settings.get(KEY_BATCH_RENAME))
    private val vaultArchiveOptions = MutableStateFlow(settings.get(KEY_VAULT_ARCHIVE_OPTIONS))
    private val renameRegexTextMode = MutableStateFlow(settings.get(KEY_RENAME_REGEX_TEXT_MODE) == "true")
    private val proxySetting = MutableStateFlow(ProxySetting.decode(settings.get(KEY_PROXY_SETTING)))
    private val downloadPath = MutableStateFlow(
        settings.get(KEY_DOWNLOAD_DIR, settings.downloadDirectoryPath),
    )
    private val askDownloadLocation = MutableStateFlow(settings.get(KEY_ASK_DOWNLOAD_LOCATION, "true") != "false")

    override suspend fun savePlaybackPosition(fileId: String, positionMs: Long) {
        settings.set(KEY_PLAYBACK_PREFIX + fileId, positionMs.toString())
        // 播放进度无限涨，超上限时清掉最旧的一批（key 有序，fileId 不是时间序，
        // 粗粒度清理即可，丢的只是断点续播位置）。
        val keys = settings.keysWithPrefix(KEY_PLAYBACK_PREFIX)
        if (keys.size > MAX_PLAYBACK_ENTRIES) {
            keys.take(keys.size - MAX_PLAYBACK_ENTRIES).forEach(settings::remove)
        }
    }

    override suspend fun getPlaybackPosition(fileId: String): Long =
        settings.get(KEY_PLAYBACK_PREFIX + fileId, "0").toLongOrNull() ?: 0L

    override suspend fun saveLastFolder(folderId: String, folderName: String, stackSerialized: String) {
        settings.set(KEY_LAST_FOLDER_ID, folderId)
        settings.set(KEY_LAST_FOLDER_NAME, folderName)
        settings.set(KEY_LAST_FOLDER_STACK, stackSerialized)
    }

    override suspend fun getLastFolder(): Triple<String, String, String> =
        Triple(
            settings.get(KEY_LAST_FOLDER_ID),
            settings.get(KEY_LAST_FOLDER_NAME, tr("我的网盘", "My drive", "マイドライブ", "내 드라이브", "我的雲端硬碟")),
            settings.get(KEY_LAST_FOLDER_STACK),
        )

    override val spoilerBlurFlow: Flow<Boolean> = spoiler.asStateFlow()
    override suspend fun setSpoilerBlurEnabled(enabled: Boolean) {
        settings.set(KEY_SPOILER, enabled.toString())
        spoiler.value = enabled
    }

    override val autoCheckUpdatesFlow: Flow<Boolean> = autoCheckUpdates.asStateFlow()
    override suspend fun setAutoCheckUpdates(enabled: Boolean) {
        settings.set(KEY_AUTO_CHECK_UPDATES, enabled.toString())
        autoCheckUpdates.value = enabled
    }

    override val autoDetectClipboardLinksFlow: Flow<Boolean> = autoDetectClipboardLinks.asStateFlow()
    override suspend fun setAutoDetectClipboardLinks(enabled: Boolean) {
        settings.set("ui.autoDetectClipboardLinks", enabled.toString())
        autoDetectClipboardLinks.value = enabled
    }

    override val reduceMotionFlow: Flow<Boolean> = reduceMotion.asStateFlow()
    override suspend fun setReduceMotion(enabled: Boolean) {
        settings.set(KEY_REDUCE_MOTION, enabled.toString())
        reduceMotion.value = enabled
        if (enabled) {
            settings.set(KEY_MOTION_PREFERENCE, "Reduced")
            motionPreference.value = "Reduced"
        } else if (motionPreference.value.equals("Reduced", ignoreCase = true)) {
            settings.remove(KEY_MOTION_PREFERENCE)
            motionPreference.value = null
        }
    }

    override val motionPreferenceFlow: Flow<String?> = motionPreference.asStateFlow()
    override suspend fun setMotionPreference(style: String?) {
        val cleaned = style?.trim()?.takeIf { it.isNotEmpty() }
        val isReduced = cleaned.equals("Reduced", ignoreCase = true)
        if (cleaned == null) settings.remove(KEY_MOTION_PREFERENCE) else settings.set(KEY_MOTION_PREFERENCE, cleaned)
        settings.set(KEY_REDUCE_MOTION, isReduced.toString())
        motionPreference.value = cleaned
        reduceMotion.value = isReduced
    }

    override val predictiveBackFlow: Flow<Boolean> = predictiveBack.asStateFlow()
    override suspend fun setPredictiveBack(enabled: Boolean) {
        settings.set(KEY_PREDICTIVE_BACK, enabled.toString())
        predictiveBack.value = enabled
    }

    override val maxConcurrentDownloadsFlow: Flow<Int> = maxConcurrentDownloads.asStateFlow()
    override suspend fun setMaxConcurrentDownloads(count: Int) {
        val clamped = DownloadConcurrencyDefaults.sanitize(count)
        settings.set(KEY_MAX_CONCURRENT_DOWNLOADS, clamped.toString())
        maxConcurrentDownloads.value = clamped
    }

    override val hardwareDecodingFlow: Flow<Boolean> = hardwareDecoding.asStateFlow()
    override suspend fun setHardwareDecoding(enabled: Boolean) {
        settings.set(KEY_HARDWARE_DECODING, enabled.toString())
        hardwareDecoding.value = enabled
    }

    override val playbackMaxHeightFlow: Flow<Int> = playbackMaxHeight.asStateFlow()
    override suspend fun setPlaybackMaxHeight(height: Int) {
        settings.set(KEY_PLAYBACK_MAX_HEIGHT, height.toString())
        playbackMaxHeight.value = height
    }

    override val downloadMaxHeightFlow: Flow<Int?> = downloadMaxHeight.asStateFlow()
    override suspend fun setDownloadMaxHeight(height: Int?) {
        if (height == null) settings.remove(KEY_DOWNLOAD_MAX_HEIGHT) else settings.set(KEY_DOWNLOAD_MAX_HEIGHT, height.toString())
        downloadMaxHeight.value = height
    }

    override val playerSeekStepSecondsFlow: Flow<Int> = playerSeekStepSeconds.asStateFlow()
    override suspend fun setPlayerSeekStepSeconds(seconds: Int) {
        settings.set(KEY_PLAYER_SEEK_STEP_SECONDS, seconds.toString())
        playerSeekStepSeconds.value = seconds
    }

    override val playerBoostSpeedFlow: Flow<Float> = playerBoostSpeed.asStateFlow()
    override suspend fun setPlayerBoostSpeed(speed: Float) {
        settings.set(KEY_PLAYER_BOOST_SPEED, speed.toString())
        playerBoostSpeed.value = speed
    }

    override val folderMapOpenFlow: Flow<Boolean> = folderMapOpen.asStateFlow()
    override suspend fun setFolderMapOpen(open: Boolean) {
        settings.set(KEY_FOLDER_MAP_OPEN, open.toString())
        folderMapOpen.value = open
    }

    override val folderMapPinnedFlow: Flow<Boolean> = folderMapPinned.asStateFlow()
    override suspend fun setFolderMapPinned(pinned: Boolean) {
        settings.set(KEY_FOLDER_MAP_PINNED, pinned.toString())
        folderMapPinned.value = pinned
    }

    override val heuristicFilterFlow: Flow<Boolean> = heuristic.asStateFlow()
    override suspend fun setHeuristicFilterEnabled(enabled: Boolean) {
        settings.set(KEY_HEURISTIC, enabled.toString())
        heuristic.value = enabled
    }

    override val nameParsingFlow: Flow<Boolean> = nameParsing.asStateFlow()
    override suspend fun setNameParsingEnabled(enabled: Boolean) {
        settings.set(KEY_NAME_PARSING, enabled.toString())
        nameParsing.value = enabled
    }

    override val bundleSubtitlesFlow: Flow<Boolean> = bundleSubtitles.asStateFlow()
    override suspend fun setBundleSubtitlesEnabled(enabled: Boolean) {
        settings.set(KEY_BUNDLE_SUBTITLES, enabled.toString())
        bundleSubtitles.value = enabled
    }

    override val autoCleanNamesFlow: Flow<Boolean> = autoCleanNames.asStateFlow()
    override suspend fun setAutoCleanNamesEnabled(enabled: Boolean) {
        settings.set(KEY_AUTO_CLEAN_NAMES, enabled.toString())
        autoCleanNames.value = enabled
    }

    override val autoDeleteTrashedItemsFlow: Flow<Boolean> = autoDeleteTrashedItems.asStateFlow()
    override suspend fun setAutoDeleteTrashedItems(enabled: Boolean) {
        settings.set(KEY_AUTO_DELETE_TRASHED_ITEMS, enabled.toString())
        autoDeleteTrashedItems.value = enabled
    }

    override val showMoveToTrashBesideStarFlow: Flow<Boolean> = showMoveToTrashBesideStar.asStateFlow()
    override suspend fun setShowMoveToTrashBesideStar(show: Boolean) {
        settings.set(KEY_SHOW_MOVE_TO_TRASH_BESIDE_STAR, show.toString())
        showMoveToTrashBesideStar.value = show
    }

    override val showCloudDownloadRemainingInAddLinkFlow: Flow<Boolean> = showCloudDownloadRemainingInAddLink.asStateFlow()
    override suspend fun setShowCloudDownloadRemainingInAddLink(show: Boolean) {
        settings.set(KEY_SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK, show.toString())
        showCloudDownloadRemainingInAddLink.value = show
    }

    override val showStorageUsagePieInAccountMenuFlow: Flow<Boolean> = showStorageUsagePieInAccountMenu.asStateFlow()
    override suspend fun setShowStorageUsagePieInAccountMenu(show: Boolean) {
        settings.set(KEY_SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU, show.toString())
        showStorageUsagePieInAccountMenu.value = show
    }

    override val driveActionMenuCustomizationFlow: Flow<String> = driveActionMenuCustomization.asStateFlow()
    override suspend fun setDriveActionMenuCustomization(value: String) {
        settings.set(KEY_DRIVE_ACTION_MENU_CUSTOMIZATION, value)
        driveActionMenuCustomization.value = value
    }

    override val settingsSyncFlow: Flow<Boolean> = settingsSync.asStateFlow()
    override suspend fun setSettingsSyncEnabled(enabled: Boolean) {
        settings.set(KEY_SETTINGS_SYNC, enabled.toString())
        settingsSync.value = enabled
    }

    override val syncPlayHistoryFlow: Flow<Boolean> = syncPlayHistory.asStateFlow()
    override suspend fun setSyncPlayHistoryEnabled(enabled: Boolean) {
        settings.set(KEY_SYNC_PLAY_HISTORY, enabled.toString())
        syncPlayHistory.value = enabled
    }

    override val themeModeFlow: Flow<String?> = themeMode.asStateFlow()
    override suspend fun setThemeMode(mode: String) {
        settings.set(KEY_THEME_MODE, mode)
        themeMode.value = mode
    }

    override val themeSeedFlow: Flow<String?> = themeSeed.asStateFlow()
    override suspend fun setThemeSeed(seed: String?) {
        val sanitized = seed?.takeUnless { it.equals("EINK", ignoreCase = true) }
        settings.set(KEY_THEME_SEED, sanitized.orEmpty())
        themeSeed.value = sanitized
    }

    override val pureBlackFlow: Flow<Boolean> = pureBlack.asStateFlow()
    override suspend fun setPureBlack(enabled: Boolean) {
        settings.set(KEY_PURE_BLACK, enabled.toString())
        pureBlack.value = enabled
    }

    override val einkModeFlow: Flow<Boolean> = einkMode.asStateFlow()
    override suspend fun setEinkMode(enabled: Boolean) {
        settings.set(KEY_EINK_MODE, enabled.toString())
        einkMode.value = enabled
    }

    override val currentSnapshot: PikoPreferencesSnapshot
        get() = PikoPreferencesSnapshot(
            appLanguage = language.value,
            themeMode = themeMode.value,
            themeSeed = themeSeed.value,
            pureBlack = pureBlack.value,
            autoDeleteTrashedItems = autoDeleteTrashedItems.value,
            showMoveToTrashBesideStar = showMoveToTrashBesideStar.value,
            showCloudDownloadRemainingInAddLink = showCloudDownloadRemainingInAddLink.value,
            showStorageUsagePieInAccountMenu = showStorageUsagePieInAccountMenu.value,
            einkMode = einkMode.value,
            spoilerBlurEnabled = spoiler.value,
            reduceMotion = reduceMotion.value,
            motionPreference = motionPreference.value,
            predictiveBack = predictiveBack.value,
            maxConcurrentDownloads = maxConcurrentDownloads.value,
            hardwareDecoding = hardwareDecoding.value,
            playbackMaxHeight = playbackMaxHeight.value,
            driveViewMode = driveViewMode.value,
            driveSortOrder = driveSortOrder.value,
            foldersFirst = foldersFirst.value,
            perFolderSort = perFolderSort.value,
            aiSubtitleLanguage = aiSubtitleLanguage.value,
            aiSubtitleOnDemand = aiSubtitleOnDemand.value,
            aiSubtitleSavedSeconds = aiSubtitleSavedSeconds.value,
            galleryShowImages = galleryShowImages.value,
            sidebarCollapsed = sidebarCollapsed.value,
            showExtensions = showExtensions.value,
            proxySetting = proxySetting.value,
            tileSizes = tileSizes.value.mapValues { it.value.value },
            playerLayout = playerLayout.value,
            subtitleStyle = subtitleStyle.value,
            onlineSubtitlePrefs = onlineSubtitlePrefs.value,
            driveAppearance = driveAppearance.value,
            skipFeedExitConfirm = skipFeedExitConfirm.value,
            cacheMaxBytes = cacheMaxBytes.value,
            cacheMaxAgeDays = cacheMaxAgeDays.value,
            playbackCacheEnabled = playbackCacheEnabled.value,
            resumePlaybackEnabled = resumePlaybackEnabled.value,
            askDownloadLocation = askDownloadLocation.value,
            clipVolume = clipVolume.value,
            clipMuted = clipMuted.value,
        )

    override fun currentTileSize(view: String): String = tileSize(view).value

    override val driveViewModeFlow: Flow<String> = driveViewMode.asStateFlow()
    override suspend fun setDriveViewMode(mode: String) {
        settings.set(KEY_DRIVE_VIEW_MODE, mode)
        driveViewMode.value = mode
    }

    private val tileSizes = MutableStateFlow<Map<String, MutableStateFlow<String>>>(emptyMap())

    private fun tileSize(view: String): MutableStateFlow<String> {
        while (true) {
            val current = tileSizes.value
            current[view]?.let { return it }
            val created = MutableStateFlow(settings.get(tileSizeKey(view)))
            if (tileSizes.compareAndSet(current, current + (view to created))) return created
        }
    }

    override fun driveTileSizeFlow(view: String): Flow<String> = tileSize(view).asStateFlow()
    override suspend fun setDriveTileSize(view: String, size: String) {
        settings.set(tileSizeKey(view), size)
        tileSize(view).value = size
    }

    override val sidebarCollapsedFlow: Flow<Boolean> = sidebarCollapsed.asStateFlow()
    override suspend fun setSidebarCollapsed(collapsed: Boolean) {
        settings.set(KEY_SIDEBAR_COLLAPSED, collapsed.toString())
        sidebarCollapsed.value = collapsed
    }

    override val showExtensionsFlow: Flow<Boolean> = showExtensions.asStateFlow()
    override suspend fun setShowExtensions(show: Boolean) {
        settings.set(KEY_SHOW_EXTENSIONS, show.toString())
        showExtensions.value = show
    }

    override val clipPanelFlow: Flow<SidePanelPrefs> = clipPanel.asStateFlow()
    override suspend fun setClipPanelOpen(open: Boolean) {
        settings.set(KEY_CLIP_PANEL_OPEN, open.toString())
        clipPanel.value = clipPanel.value.copy(open = open)
    }
    override suspend fun setClipPanelWidth(widthDp: Float) {
        settings.set(KEY_CLIP_PANEL_WIDTH, widthDp.toString())
        clipPanel.value = clipPanel.value.copy(widthDp = widthDp)
    }


    override val pikpakDomainFlow: Flow<String> = pikpakDomain.asStateFlow()
    override suspend fun setPikpakDomain(root: String) {
        settings.set(KEY_PIKPAK_DOMAIN, root)
        pikpakDomain.value = root
    }

    override val snailModeFlow: Flow<SnailMode> = snailMode.asStateFlow()
    override suspend fun setSnailMode(mode: SnailMode) {
        settings.set(KEY_SNAIL_ENABLED, mode.enabled.toString())
        settings.set(KEY_SNAIL_DOWNLOAD, mode.downloadKiBps.toString())
        settings.set(KEY_SNAIL_UPLOAD, mode.uploadKiBps.toString())
        snailMode.value = mode
    }

    override val downloadDirPathFlow: Flow<String> = downloadPath.asStateFlow()

    override suspend fun setDownloadDirPath(path: String) {
        // 空路径是「恢复默认」，与 Android 端同一约定
        settings.setDownloadDirectory(path)
        settings.set(KEY_DOWNLOAD_DIR, path)
        downloadPath.value = path
    }

    override suspend fun getDownloadDirPath(): String = downloadPath.value

    override val askDownloadLocationFlow: Flow<Boolean> = askDownloadLocation.asStateFlow()
    override suspend fun setAskDownloadLocation(enabled: Boolean) {
        settings.set(KEY_ASK_DOWNLOAD_LOCATION, enabled.toString())
        askDownloadLocation.value = enabled
    }

    override suspend fun loadDownloadTasks(): String = settings.get(KEY_DOWNLOAD_TASKS)

    override suspend fun saveDownloadTasks(serialized: String) {
        settings.set(KEY_DOWNLOAD_TASKS, serialized)
    }

    override suspend fun loadUploadTasks(): String = settings.get(KEY_UPLOAD_TASKS)

    override suspend fun saveUploadTasks(serialized: String) {
        settings.set(KEY_UPLOAD_TASKS, serialized)
    }

    override suspend fun loadUploadCredentials(taskId: String): String? =
        withSecrets {
            runCatching { secrets.read(uploadCredentialsKey(taskId))?.decodeToString() }
                .onFailure { PikoLog.w(TAG, "Failed to read upload credentials for task=$taskId", it) }
                .getOrThrow()
        }

    override suspend fun saveUploadCredentials(taskId: String, serialized: String) =
        withSecrets {
            runCatching { secrets.write(uploadCredentialsKey(taskId), serialized.encodeToByteArray()) }
                .onFailure { PikoLog.w(TAG, "Failed to save upload credentials for task=$taskId", it) }
                .getOrThrow()
        }

    override suspend fun clearUploadCredentials(taskId: String) =
        withSecrets {
            runCatching { secrets.delete(uploadCredentialsKey(taskId)) }
                .onFailure { PikoLog.w(TAG, "Failed to delete upload credentials for task=$taskId", it) }
                .getOrThrow()
        }

    override suspend fun loadOfflinePacks(): String = settings.get(KEY_OFFLINE_PACKS)

    override suspend fun saveOfflinePacks(serialized: String) {
        settings.set(KEY_OFFLINE_PACKS, serialized)
    }

    override suspend fun loadLegacyArchivePasswords(): String = settings.get(KEY_ARCHIVE_PASSWORDS)

    override suspend fun clearLegacyArchivePasswords() {
        settings.remove(KEY_ARCHIVE_PASSWORDS)
    }

    private suspend fun <T> withSecrets(block: () -> T): T =
        secretsLock.withLock { withContext(Dispatchers.IO) { block() } }

    override val recentMoveTargetsFlow: Flow<String> = recentMoveTargets.asStateFlow()
    override suspend fun saveRecentMoveTargets(serialized: String) {
        settings.set(KEY_RECENT_MOVE_TARGETS, serialized)
        recentMoveTargets.value = serialized
    }

    override val pinnedFoldersFlow: Flow<String> = pinnedFolders.asStateFlow()
    override suspend fun savePinnedFolders(serialized: String) {
        settings.set(KEY_PINNED_FOLDERS, serialized)
        pinnedFolders.value = serialized
    }

    override val foldersFirstFlow: Flow<Boolean> = foldersFirst.asStateFlow()
    override suspend fun setFoldersFirst(enabled: Boolean) {
        settings.set(KEY_FOLDERS_FIRST, enabled.toString())
        foldersFirst.value = enabled
    }

    override val batchRenameFlow: Flow<String> = batchRename.asStateFlow()
    override suspend fun saveBatchRename(serialized: String) {
        settings.set(KEY_BATCH_RENAME, serialized)
        batchRename.value = serialized
    }

    override val vaultArchiveOptionsFlow: Flow<String> = vaultArchiveOptions.asStateFlow()
    override suspend fun saveVaultArchiveOptions(serialized: String) {
        settings.set(KEY_VAULT_ARCHIVE_OPTIONS, serialized)
        vaultArchiveOptions.value = serialized
    }

    override val renameRegexTextModeFlow: Flow<Boolean> = renameRegexTextMode.asStateFlow()
    override suspend fun setRenameRegexTextMode(enabled: Boolean) {
        settings.set(KEY_RENAME_REGEX_TEXT_MODE, enabled.toString())
        renameRegexTextMode.value = enabled
    }

    override val proxySettingFlow: Flow<ProxySetting> = proxySetting.asStateFlow()
    override suspend fun saveProxySetting(setting: ProxySetting) {
        settings.set(KEY_PROXY_SETTING, setting.encode())
        proxySetting.value = setting
    }

    override suspend fun getIgnoredUpdateVersion(): String? = settings.get(KEY_IGNORED_UPDATE).ifEmpty { null }

    override suspend fun setIgnoredUpdateVersion(version: String) {
        settings.set(KEY_IGNORED_UPDATE, version)
    }

    private val saveAsReference = MutableStateFlow(settings.get(KEY_SAVE_AS_REFERENCE, "false").toBoolean())
    override val saveAsReferenceFlow: Flow<Boolean> = saveAsReference.asStateFlow()
    override suspend fun setSaveAsReference(enabled: Boolean) {
        settings.set(KEY_SAVE_AS_REFERENCE, enabled.toString())
        saveAsReference.value = enabled
    }

    private val metaTubeUrl = MutableStateFlow(settings.get(KEY_METATUBE_URL))
    override val metaTubeUrlFlow: Flow<String> = metaTubeUrl.asStateFlow()
    override suspend fun setMetaTubeUrl(url: String) {
        settings.set(KEY_METATUBE_URL, url)
        metaTubeUrl.value = url
    }

    private val metaTubeUrlsByAccount = MutableStateFlow<Map<String, MutableStateFlow<String>>>(emptyMap())

    private fun metaTubeUrlState(account: String): MutableStateFlow<String> {
        while (true) {
            val current = metaTubeUrlsByAccount.value
            current[account]?.let { return it }
            val created = MutableStateFlow(settings.get(metaTubeUrlAccountKey(account)))
            if (metaTubeUrlsByAccount.compareAndSet(current, current + (account to created))) return created
        }
    }

    override fun metaTubeUrlFlowFor(account: String): Flow<String> =
        if (account.isBlank()) flowOf("") else metaTubeUrlState(account).asStateFlow()

    override suspend fun setMetaTubeUrlFor(account: String, url: String) {
        if (account.isBlank()) return
        val key = metaTubeUrlAccountKey(account)
        if (url.isEmpty()) settings.remove(key) else settings.set(key, url)
        metaTubeUrlState(account).value = url
    }

    /** null 是还没从保管处读出来。读不出来时当作没填，与解压密码同一取舍。 */
    private val metaTubeToken = MutableStateFlow<String?>(null)
    override val metaTubeTokenFlow: Flow<String> = metaTubeToken.onStart {
        if (metaTubeToken.value == null) {
            val stored = withSecrets { runCatching { secrets.read(SECRET_METATUBE_TOKEN)?.decodeToString() } }
            metaTubeToken.compareAndSet(null, stored.onFailure { PikoLog.w(TAG, "Failed to read MetaTube token from secret vault", it) }.getOrNull().orEmpty())
        }
    }.filterNotNull()

    override suspend fun setMetaTubeToken(token: String) {
        withSecrets {
            runCatching {
                if (token.isEmpty()) secrets.delete(SECRET_METATUBE_TOKEN) else secrets.write(SECRET_METATUBE_TOKEN, token.encodeToByteArray())
            }.onFailure { PikoLog.w(TAG, "Failed to update MetaTube token in secret vault", it) }.getOrThrow()
        }
        metaTubeToken.value = token
    }

    private val metaTubeTokensByAccount = MutableStateFlow<Map<String, MutableStateFlow<String?>>>(emptyMap())

    private fun metaTubeTokenState(account: String): MutableStateFlow<String?> {
        while (true) {
            val current = metaTubeTokensByAccount.value
            current[account]?.let { return it }
            val created = MutableStateFlow<String?>(null)
            if (metaTubeTokensByAccount.compareAndSet(current, current + (account to created))) return created
        }
    }

    override fun metaTubeTokenFlowFor(account: String): Flow<String> {
        if (account.isBlank()) return flowOf("")
        val state = metaTubeTokenState(account)
        val secretKey = metaTubeTokenAccountKey(account)
        return state.onStart {
            if (state.value == null) {
                val stored = withSecrets { runCatching { secrets.read(secretKey)?.decodeToString() } }
                state.compareAndSet(
                    null,
                    stored.onFailure { PikoLog.w(TAG, "Failed to read per-account MetaTube token from secret vault", it) }
                        .getOrNull().orEmpty(),
                )
            }
        }.filterNotNull()
    }

    override suspend fun setMetaTubeTokenFor(account: String, token: String) {
        if (account.isBlank()) return
        val secretKey = metaTubeTokenAccountKey(account)
        withSecrets {
            runCatching {
                if (token.isEmpty()) secrets.delete(secretKey) else secrets.write(secretKey, token.encodeToByteArray())
            }.onFailure { PikoLog.w(TAG, "Failed to update per-account MetaTube token in secret vault", it) }.getOrThrow()
        }
        metaTubeTokenState(account).value = token
    }

    private val tmdbApiKey = MutableStateFlow<String?>(null)
    override val tmdbApiKeyFlow: Flow<String> = tmdbApiKey.onStart {
        if (tmdbApiKey.value == null) {
            val stored = withSecrets { runCatching { secrets.read(SECRET_TMDB_API_KEY)?.decodeToString() } }
            tmdbApiKey.compareAndSet(
                null,
                stored.onFailure { PikoLog.w(TAG, "Failed to read TMDB API key from secret vault", it) }
                    .getOrNull().orEmpty(),
            )
        }
    }.filterNotNull()

    override suspend fun setTmdbApiKey(apiKey: String) {
        withSecrets {
            runCatching {
                if (apiKey.isEmpty()) secrets.delete(SECRET_TMDB_API_KEY) else secrets.write(SECRET_TMDB_API_KEY, apiKey.encodeToByteArray())
            }.onFailure { PikoLog.w(TAG, "Failed to update TMDB API key in secret vault", it) }.getOrThrow()
        }
        tmdbApiKey.value = apiKey
    }

    private val tmdbMirrorUrl = MutableStateFlow(settings.get(KEY_TMDB_MIRROR_URL))
    override val tmdbMirrorUrlFlow: Flow<String> = tmdbMirrorUrl.asStateFlow()
    override suspend fun setTmdbMirrorUrl(url: String) {
        settings.set(KEY_TMDB_MIRROR_URL, url)
        tmdbMirrorUrl.value = url
    }

    private val bangumiToken = MutableStateFlow<String?>(null)
    override val bangumiTokenFlow: Flow<String> = bangumiToken.onStart {
        if (bangumiToken.value == null) {
            val stored = withSecrets { runCatching { secrets.read(SECRET_BANGUMI_TOKEN)?.decodeToString() } }
            bangumiToken.compareAndSet(
                null,
                stored.onFailure { PikoLog.w(TAG, "Failed to read Bangumi token from secret vault", it) }
                    .getOrNull().orEmpty(),
            )
        }
    }.filterNotNull()

    override suspend fun setBangumiToken(token: String) {
        withSecrets {
            runCatching {
                if (token.isEmpty()) secrets.delete(SECRET_BANGUMI_TOKEN) else secrets.write(SECRET_BANGUMI_TOKEN, token.encodeToByteArray())
            }.onFailure { PikoLog.w(TAG, "Failed to update Bangumi token in secret vault", it) }.getOrThrow()
        }
        bangumiToken.value = token
    }

    private val bangumiMirrorUrl = MutableStateFlow(settings.get(KEY_BANGUMI_MIRROR_URL))
    override val bangumiMirrorUrlFlow: Flow<String> = bangumiMirrorUrl.asStateFlow()
    override suspend fun setBangumiMirrorUrl(url: String) {
        settings.set(KEY_BANGUMI_MIRROR_URL, url)
        bangumiMirrorUrl.value = url
    }

    private val nfoMetadataEnabled = MutableStateFlow(settings.get(KEY_NFO_METADATA_ENABLED, "true") != "false")
    override val nfoMetadataEnabledFlow: Flow<Boolean> = nfoMetadataEnabled.asStateFlow()
    override suspend fun setNfoMetadataEnabled(enabled: Boolean) {
        settings.set(KEY_NFO_METADATA_ENABLED, enabled.toString())
        nfoMetadataEnabled.value = enabled
    }

    private val mediaLibraryActiveSectionId = MutableStateFlow(
        settings.get(KEY_MEDIA_LIBRARY_ACTIVE_SECTION_ID).trim().takeIf { it.isNotEmpty() },
    )
    override val mediaLibraryActiveSectionIdFlow: StateFlow<String?> = mediaLibraryActiveSectionId.asStateFlow()
    override suspend fun setMediaLibraryActiveSectionId(sectionId: String?) {
        val cleaned = sectionId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned == null) {
            settings.remove(KEY_MEDIA_LIBRARY_ACTIVE_SECTION_ID)
        } else {
            settings.set(KEY_MEDIA_LIBRARY_ACTIVE_SECTION_ID, cleaned)
        }
        mediaLibraryActiveSectionId.value = cleaned
    }

    private val mediaLibraryShowCarousel = MutableStateFlow(
        settings.get(KEY_MEDIA_LIBRARY_SHOW_CAROUSEL, "false") == "true",
    )
    override val mediaLibraryShowCarouselFlow: StateFlow<Boolean> = mediaLibraryShowCarousel.asStateFlow()
    override suspend fun setMediaLibraryShowCarousel(show: Boolean) {
        settings.set(KEY_MEDIA_LIBRARY_SHOW_CAROUSEL, show.toString())
        mediaLibraryShowCarousel.value = show
    }

    private companion object {
        const val TAG = "Credentials"
        const val SECRET_METATUBE_TOKEN = "metatube-token"
        const val KEY_METATUBE_URL = "scrape.metaTubeUrl"
        const val SECRET_TMDB_API_KEY = "tmdb-api-key"
        const val KEY_TMDB_MIRROR_URL = "scrape.tmdbMirrorUrl"
        const val SECRET_BANGUMI_TOKEN = "bangumi-token"
        const val KEY_BANGUMI_MIRROR_URL = "scrape.bangumiMirrorUrl"
        const val KEY_NFO_METADATA_ENABLED = "scrape.nfoMetadataEnabled"
        const val KEY_MEDIA_LIBRARY_ACTIVE_SECTION_ID = "library.activeSectionId"
        const val KEY_MEDIA_LIBRARY_SHOW_CAROUSEL = "library.showCarousel"
        fun metaTubeUrlAccountKey(account: String) = "$KEY_METATUBE_URL.${accountPreferenceKey(account)}"
        fun metaTubeTokenAccountKey(account: String) = "$SECRET_METATUBE_TOKEN-${accountPreferenceKey(account)}"
        const val KEY_SAVE_AS_REFERENCE = "instant.saveAsReference"
        const val KEY_FOLDERS_FIRST = "drive.foldersFirst"

        fun uploadCredentialsKey(taskId: String) = "upload-$taskId"

        const val MAX_PLAYBACK_ENTRIES = 500
        const val KEY_DOWNLOAD_TASKS = "download.tasks"
        const val KEY_OFFLINE_PACKS = "download.offlinePacks"
        const val KEY_UPLOAD_TASKS = "upload.tasks"
        /** 1.1.0 全机一份明文存解压密码的位置，只在迁移时读。之后按账号存入平台会话保管处（如 DesktopSessionStore / VaultSessionStore）。 */
        const val KEY_ARCHIVE_PASSWORDS = "drive.archivePasswords"
        const val KEY_RECENT_MOVE_TARGETS = "drive.recentMoveTargets"
        const val KEY_PINNED_FOLDERS = "drive.pinnedFolders"
        const val KEY_BATCH_RENAME = "drive.batchRename"
        const val KEY_VAULT_ARCHIVE_OPTIONS = "drive.vaultArchiveOptions"
        const val KEY_RENAME_REGEX_TEXT_MODE = "drive.renameRegexTextMode"
        const val KEY_PROXY_SETTING = "network.proxy"
        const val KEY_IGNORED_UPDATE = "update.ignoredVersion"
        const val KEY_SPOILER = "ui.spoilerBlur"
        const val KEY_AUTO_CHECK_UPDATES = "update.autoCheck"
        const val KEY_REDUCE_MOTION = "ui.reduceMotion"
        const val KEY_MOTION_PREFERENCE = "ui.motionPreference"
        const val KEY_PREDICTIVE_BACK = "ui.predictiveBack"
        const val KEY_MAX_CONCURRENT_DOWNLOADS = "download.maxConcurrent"
        const val KEY_HARDWARE_DECODING = "player.hardwareDecoding"
        const val KEY_PLAYBACK_MAX_HEIGHT = "player.maxHeight"
        // 不沿用开发期的 download.maxHeight，理由同 Android 的 DOWNLOAD_MAX_HEIGHT
        const val KEY_DOWNLOAD_MAX_HEIGHT = "download.defaultMaxHeight"
        const val KEY_PLAYER_SEEK_STEP_SECONDS = "player.seekStepSeconds"
        const val KEY_PLAYER_BOOST_SPEED = "player.boostSpeed"
        const val KEY_CLIP_VOLUME = "player.clipVolume"
        const val KEY_CLIP_MUTED = "player.clipMuted"
        const val KEY_PLAYER_LAYOUT = "player.layout"
        const val KEY_SUBTITLE_STYLE = "player.subtitleStyle"
        const val KEY_ONLINE_SUBTITLE_PREFS = "player.onlineSubtitlePrefs"
        const val KEY_DRIVE_APPEARANCE = "drive.appearance"
        const val KEY_SKIP_FEED_EXIT_CONFIRM = "ui.skipFeedExitConfirm"
        const val KEY_CACHE_MAX_BYTES = "cache.maxBytes"
        const val KEY_CACHE_MAX_AGE_DAYS = "cache.maxAgeDays"
        const val KEY_PLAYBACK_CACHE_ENABLED = "cache.playbackEnabled"
        const val KEY_RESUME_PLAYBACK_ENABLED = "player.resumePlayback"
        const val KEY_FOLDER_MAP_OPEN = "ui.folderMapOpen"
        const val KEY_FOLDER_MAP_PINNED = "ui.folderMapPinned"
        const val KEY_HEURISTIC = "ui.heuristicFilter"
        const val KEY_BUNDLE_SUBTITLES = "ui.bundleSubtitles"
        const val KEY_AUTO_CLEAN_NAMES = "drive.autoCleanNames"
        const val KEY_AUTO_DELETE_TRASHED_ITEMS = "drive.autoDeleteTrashedItems"
        const val KEY_SHOW_MOVE_TO_TRASH_BESIDE_STAR = "drive.showMoveToTrashBesideStar"
        const val KEY_SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK = "drive.showCloudDownloadRemainingInAddLink"
        const val KEY_SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU = "ui.showStorageUsagePieInAccountMenu"
        const val KEY_DRIVE_ACTION_MENU_CUSTOMIZATION = "drive.actionMenuCustomization"
        const val KEY_SETTINGS_SYNC = "sync.settings"
        const val KEY_SYNC_PLAY_HISTORY = "player.syncPlayHistory"
        const val KEY_NAME_PARSING = "ui.nameParsing"
        const val KEY_GRID_VIEW = "ui.gridView"
        const val KEY_DRIVE_VIEW_MODE = "ui.driveViewMode"
        fun tileSizeKey(view: String) = "ui.drive.tileSize.$view"
        const val KEY_CLIP_PANEL_OPEN = "ui.clipPanel.open"
        const val KEY_CLIP_PANEL_WIDTH = "ui.clipPanel.width"
        const val KEY_SIDEBAR_COLLAPSED = "ui.sidebar.collapsed"
        const val KEY_SHOW_EXTENSIONS = "ui.drive.showExtensions"
        const val KEY_PIKPAK_DOMAIN = "network.pikpakDomain"
        const val KEY_SNAIL_ENABLED = "transfer.snail.enabled"
        const val KEY_SNAIL_DOWNLOAD = "transfer.snail.downloadKiBps"
        const val KEY_SNAIL_UPLOAD = "transfer.snail.uploadKiBps"
        // 沿用 Fluent 版设置页的键，旧值是小写的 system、light、dark，解析时不分大小写
        const val KEY_THEME_MODE = "themeMode"
        const val KEY_THEME_SEED = "ui.themeSeed"
        const val KEY_PURE_BLACK = "ui.pureBlack"
        const val KEY_EINK_MODE = "ui.einkMode"
        const val KEY_DOWNLOAD_DIR = "download.directory"
        const val KEY_ASK_DOWNLOAD_LOCATION = "download.askLocation"
        const val KEY_LAST_FOLDER_ID = "drive.lastFolderId"
        const val KEY_LAST_FOLDER_NAME = "drive.lastFolderName"
        const val KEY_LAST_FOLDER_STACK = "drive.lastFolderStack"
        const val KEY_PLAYBACK_PREFIX = "playback."
    }
}
