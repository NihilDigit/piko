package dev.piko.data.auth

import dev.piko.shared.i18n.tr

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.piko.shared.data.DriveAppearancePrefs
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.player.PlayerLayoutPrefs
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.media.player.decodePlayerLayoutPrefs
import dev.piko.shared.media.player.encodePlayerLayoutPrefs
import dev.piko.shared.media.subtitle.OnlineSubtitlePrefs
import dev.piko.shared.net.ProxySetting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking

// 文件损坏时整份重置而不是抛 CorruptionException：首读发生在 appScope 的恢复登录里，
// 那里抛出的异常没有人接，结果是每次冷启动都崩，只能清数据
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "piko_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        PikoLog.e(TAG, "DataStore piko_preferences corrupted; resetting to empty preferences", ex)
        emptyPreferences()
    },
)

/** 1.1.0 全机一份的解压密码，明文。之后按账号存在 AndroidPikoSessionStore，这里只在迁移时读。 */
private val LEGACY_ARCHIVE_PASSWORDS = stringPreferencesKey("archive_passwords")

private const val TAG = "Preferences"

/**
 * 续播进度单独一个文件。Preferences DataStore 每次写入都整份重写文件，而进度是每个看过的
 * 视频一个键、只增不减，混在主文件里会让每一次写偏好、每一次冷启动读偏好都越来越慢。
 */
private val Context.playbackDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "piko_playback",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        PikoLog.e(TAG, "DataStore piko_playback corrupted; resetting to empty preferences", ex)
        emptyPreferences()
    },
    produceMigrations = { context -> listOf(LegacyPlaybackPositionMigration(context.dataStore)) },
)

/** 下载任务表同理单独一个文件：整张表一个键，随任务数增长，每次状态变化都整份重写。 */
private val Context.downloadsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "piko_downloads",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        PikoLog.e(TAG, "DataStore piko_downloads corrupted; resetting to empty preferences", ex)
        emptyPreferences()
    },
)

private val DOWNLOAD_TASKS = stringPreferencesKey("download_tasks")
private val UPLOAD_TASKS = stringPreferencesKey("upload_tasks")
private val OFFLINE_PACKS = stringPreferencesKey("offline_packs")

private fun uploadCredentialsKey(taskId: String) = stringPreferencesKey("upload_credentials_$taskId")

private const val PLAYBACK_KEY_PREFIX = "playback_pos_"

private fun playbackKey(fileId: String) = longPreferencesKey("$PLAYBACK_KEY_PREFIX$fileId")

/** 把旧版本写在主偏好文件里的续播进度搬过来，并从主文件里删掉。 */
private class LegacyPlaybackPositionMigration(
    private val legacy: DataStore<Preferences>,
) : DataMigration<Preferences> {
    private suspend fun legacyEntries(): Map<Preferences.Key<*>, Any> =
        legacy.data.first().asMap().filterKeys { it.name.startsWith(PLAYBACK_KEY_PREFIX) }

    override suspend fun shouldMigrate(currentData: Preferences): Boolean = legacyEntries().isNotEmpty()

    override suspend fun migrate(currentData: Preferences): Preferences {
        val migrated = currentData.toMutablePreferences()
        legacyEntries().forEach { (key, value) ->
            val playback = longPreferencesKey(key.name)
            // 新文件里已有的进度更新，不拿旧值覆盖
            if (value is Long && migrated[playback] == null) migrated[playback] = value
        }
        return migrated.toPreferences()
    }

    override suspend fun cleanUp() {
        legacy.edit { preferences ->
            preferences.asMap().keys
                .filter { it.name.startsWith(PLAYBACK_KEY_PREFIX) }
                .forEach { preferences.remove(it) }
        }
    }
}

class SessionManager(private val context: Context) : PikoUserPreferences {
    private val stateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var cachedMainPreferences: Preferences? = null
    private val mainDataFlow: Flow<Preferences> = context.dataStore.data.onEach { cachedMainPreferences = it }
    private val playbackCacheLock = Any()
    private val lastSavedPlaybackPositions = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > 512
    }
    @Volatile
    private var lastSavedDownloadTasks: String? = null
    @Volatile
    private var lastSavedUploadTasks: String? = null
    @Volatile
    private var lastSavedOfflinePacks: String? = null

    internal fun preloadMainPreferences(): Preferences =
        cachedMainPreferences ?: runBlocking { mainDataFlow.first() }.also { cachedMainPreferences = it }

    internal fun currentAppLanguage(): AppLanguage =
        AppLanguage.fromStorage(preloadMainPreferences()[appLanguageKey])

    internal fun currentProxySetting(): ProxySetting =
        ProxySetting.decode(preloadMainPreferences()[PreferencesKeys.PROXY_SETTING].orEmpty())

    internal fun currentHardwareDecoding(): Boolean =
        preloadMainPreferences()[PreferencesKeys.HARDWARE_DECODING] ?: true

    override val currentSnapshot: PikoPreferencesSnapshot
        get() {
            val prefs = cachedMainPreferences ?: return PikoPreferencesSnapshot()
            val driveView = prefs[PreferencesKeys.DRIVE_VIEW_MODE]
                ?: if (prefs[PreferencesKeys.WATERFALL_VIEW_ENABLED] ?: true) "POSTER" else "LIST"
            val tileSizes = buildMap<String, String> {
                for ((key, value) in prefs.asMap()) {
                    val name = key.name
                    if (name.startsWith("drive_tile_size_") && value is String) {
                        put(name.removePrefix("drive_tile_size_"), value)
                    }
                }
            }
            val rawSeed = prefs[PreferencesKeys.THEME_SEED]
            val legacyEink = rawSeed.equals("EINK", ignoreCase = true)
            val motionPref = prefs[PreferencesKeys.MOTION_PREFERENCE]?.takeIf { it.isNotBlank() }
                ?: if (prefs[PreferencesKeys.REDUCE_MOTION] == true) "Reduced" else null
            return PikoPreferencesSnapshot(
                appLanguage = AppLanguage.fromStorage(prefs[appLanguageKey]),
                themeMode = prefs[PreferencesKeys.THEME_MODE],
                themeSeed = rawSeed?.takeUnless { it.equals("EINK", ignoreCase = true) },
                pureBlack = prefs[PreferencesKeys.PURE_BLACK] ?: false,
                autoDeleteTrashedItems = prefs[PreferencesKeys.AUTO_DELETE_TRASHED_ITEMS_ENABLED] ?: false,
                showMoveToTrashBesideStar = prefs[PreferencesKeys.SHOW_MOVE_TO_TRASH_BESIDE_STAR] ?: false,
                showCloudDownloadRemainingInAddLink = prefs[PreferencesKeys.SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK] ?: true,
                showStorageUsagePieInAccountMenu = prefs[PreferencesKeys.SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU] ?: true,
                einkMode = prefs[PreferencesKeys.EINK_MODE] ?: legacyEink,
                spoilerBlurEnabled = prefs[PreferencesKeys.SPOILER_BLUR_ENABLED] ?: false,
                reduceMotion = motionPref.equals("Reduced", ignoreCase = true),
                motionPreference = motionPref,
                predictiveBack = prefs[PreferencesKeys.PREDICTIVE_BACK] ?: true,
                maxConcurrentDownloads = DownloadConcurrencyDefaults.sanitize(prefs[PreferencesKeys.MAX_CONCURRENT_DOWNLOADS]),
                hardwareDecoding = prefs[PreferencesKeys.HARDWARE_DECODING] ?: true,
                playbackMaxHeight = prefs[PreferencesKeys.PLAYBACK_MAX_HEIGHT] ?: PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT,
                driveViewMode = driveView,
                driveSortOrder = prefs[PreferencesKeys.DRIVE_SORT_ORDER]?.takeIf { it.isNotBlank() } ?: "TIME_DESC",
                foldersFirst = prefs[PreferencesKeys.FOLDERS_FIRST] ?: true,
                perFolderSort = prefs[PreferencesKeys.PER_FOLDER_SORT_ENABLED] ?: false,
                aiSubtitleLanguage = prefs[PreferencesKeys.AI_SUBTITLE_LANGUAGE].orEmpty(),
                aiSubtitleOnDemand = prefs[PreferencesKeys.AI_SUBTITLE_ON_DEMAND] ?: true,
                aiSubtitleSavedSeconds = (prefs[PreferencesKeys.AI_SUBTITLE_SAVED_SECONDS] ?: 0L).coerceAtLeast(0L),
                galleryShowImages = prefs[PreferencesKeys.GALLERY_SHOW_IMAGES] ?: true,
                sidebarCollapsed = prefs[PreferencesKeys.SIDEBAR_COLLAPSED] ?: false,
                showExtensions = prefs[PreferencesKeys.SHOW_EXTENSIONS] ?: false,
                proxySetting = ProxySetting.decode(prefs[PreferencesKeys.PROXY_SETTING].orEmpty()),
                tileSizes = tileSizes,
                playerLayout = decodePlayerLayoutPrefs(prefs[PreferencesKeys.PLAYER_LAYOUT]),
                subtitleStyle = SubtitleStylePrefs.decodeJson(prefs[PreferencesKeys.SUBTITLE_STYLE]),
                onlineSubtitlePrefs = OnlineSubtitlePrefs.decode(prefs[PreferencesKeys.ONLINE_SUBTITLE_PREFS]),
                driveAppearance = DriveAppearancePrefs.decodeJson(prefs[PreferencesKeys.DRIVE_APPEARANCE]),
                skipFeedExitConfirm = prefs[PreferencesKeys.SKIP_FEED_EXIT_CONFIRM] ?: false,
                cacheMaxBytes = (prefs[PreferencesKeys.CACHE_MAX_BYTES] ?: CachePolicyDefaults.DEFAULT_MAX_BYTES).coerceAtLeast(0L),
                cacheMaxAgeDays = (prefs[PreferencesKeys.CACHE_MAX_AGE_DAYS] ?: CachePolicyDefaults.DEFAULT_MAX_AGE_DAYS).coerceAtLeast(0),
                playbackCacheEnabled = prefs[PreferencesKeys.PLAYBACK_CACHE_ENABLED] ?: true,
                resumePlaybackEnabled = prefs[PreferencesKeys.RESUME_PLAYBACK_ENABLED] ?: true,
                askDownloadLocation = prefs[PreferencesKeys.ASK_DOWNLOAD_LOCATION] ?: true,
                clipVolume = prefs[PreferencesKeys.CLIP_VOLUME]?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f,
                clipMuted = prefs[PreferencesKeys.CLIP_MUTED] ?: false,
            )
        }

    override fun currentTileSize(view: String): String =
        cachedMainPreferences?.get(PreferencesKeys.driveTileSize(view)).orEmpty()

    private val appLanguageKey = stringPreferencesKey("app_language")
    override val appLanguageFlow: Flow<AppLanguage> = preference { AppLanguage.fromStorage(it[appLanguageKey]) }
    override suspend fun setAppLanguage(language: AppLanguage) {
        cachedMainPreferences = context.dataStore.edit { it[appLanguageKey] = language.tag }
    }

    private object PreferencesKeys {
        val SAVE_AS_REFERENCE = booleanPreferencesKey("save_as_reference")
        val DOWNLOAD_DIR_PATH = stringPreferencesKey("download_dir_path")
        val ASK_DOWNLOAD_LOCATION = booleanPreferencesKey("ask_download_location")
        val SPOILER_BLUR_ENABLED = booleanPreferencesKey("spoiler_blur_enabled")
        val AUTO_CHECK_UPDATES = booleanPreferencesKey("auto_check_updates")
        val AUTO_DETECT_CLIPBOARD_LINKS = booleanPreferencesKey("auto_detect_clipboard_links")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val MOTION_PREFERENCE = stringPreferencesKey("motion_preference")
        val PREDICTIVE_BACK = booleanPreferencesKey("predictive_back")
        val MAX_CONCURRENT_DOWNLOADS = intPreferencesKey("max_concurrent_downloads")
        val HARDWARE_DECODING = booleanPreferencesKey("hardware_decoding")
        val PLAYBACK_MAX_HEIGHT = intPreferencesKey("playback_max_height")
        // 不沿用开发期的 download_max_height：那时它只是对话框的默认选中，存过的值换到新语义就成了「不再询问」
        val DOWNLOAD_MAX_HEIGHT = intPreferencesKey("download_default_max_height")
        val PLAYER_SEEK_STEP_SECONDS = intPreferencesKey("player_seek_step_seconds")
        val PLAYER_BOOST_SPEED = floatPreferencesKey("player_boost_speed")
        val CLIP_AUTO_EXTEND = booleanPreferencesKey("clip_auto_extend")
        val CLIP_VOLUME = floatPreferencesKey("clip_volume")
        val CLIP_MUTED = booleanPreferencesKey("clip_muted")
        val PLAYER_LAYOUT = stringPreferencesKey("player_layout")
        val SUBTITLE_STYLE = stringPreferencesKey("subtitle_style")
        val ONLINE_SUBTITLE_PREFS = stringPreferencesKey("online_subtitle_prefs")
        val DRIVE_APPEARANCE = stringPreferencesKey("drive_appearance")
        val SKIP_FEED_EXIT_CONFIRM = booleanPreferencesKey("skip_feed_exit_confirm")
        val CACHE_MAX_BYTES = longPreferencesKey("cache_max_bytes")
        val CACHE_MAX_AGE_DAYS = intPreferencesKey("cache_max_age_days")
        val PLAYBACK_CACHE_ENABLED = booleanPreferencesKey("playback_cache_enabled")
        val RESUME_PLAYBACK_ENABLED = booleanPreferencesKey("resume_playback_enabled")
        val FOLDER_MAP_OPEN = booleanPreferencesKey("folder_map_open")
        val FOLDER_MAP_PINNED = booleanPreferencesKey("folder_map_pinned")
        val HEURISTIC_FILTER_ENABLED = booleanPreferencesKey("heuristic_filter_enabled")
        val BUNDLE_SUBTITLES_ENABLED = booleanPreferencesKey("bundle_subtitles_enabled")
        val AUTO_CLEAN_NAMES_ENABLED = booleanPreferencesKey("auto_clean_names_enabled")
        val AUTO_DELETE_TRASHED_ITEMS_ENABLED = booleanPreferencesKey("auto_delete_trashed_items_enabled")
        val SHOW_MOVE_TO_TRASH_BESIDE_STAR = booleanPreferencesKey("show_move_to_trash_beside_star")
        val SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK = booleanPreferencesKey("show_cloud_download_remaining_in_add_link")
        val SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU = booleanPreferencesKey("show_storage_usage_pie_in_account_menu")
        val DRIVE_ACTION_MENU_CUSTOMIZATION = stringPreferencesKey("drive_action_menu_customization")
        val SETTINGS_SYNC_ENABLED = booleanPreferencesKey("settings_sync_enabled")
        val SYNC_PLAY_HISTORY_ENABLED = booleanPreferencesKey("sync_play_history_enabled")
        val NAME_PARSING_ENABLED = booleanPreferencesKey("name_parsing_enabled")
        val WATERFALL_VIEW_ENABLED = booleanPreferencesKey("waterfall_view_enabled")
        val DRIVE_VIEW_MODE = stringPreferencesKey("drive_view_mode")
        fun driveTileSize(view: String) = stringPreferencesKey("drive_tile_size_$view")
        val CLIP_PANEL_OPEN = booleanPreferencesKey("clip_panel_open")
        val CLIP_PANEL_WIDTH = floatPreferencesKey("clip_panel_width")
        val SIDEBAR_COLLAPSED = booleanPreferencesKey("sidebar_collapsed")
        val SHOW_EXTENSIONS = booleanPreferencesKey("show_extensions")
        val PIKPAK_DOMAIN = stringPreferencesKey("pikpak_domain")
        val SNAIL_ENABLED = booleanPreferencesKey("snail_enabled")
        val SNAIL_DOWNLOAD_KIBPS = intPreferencesKey("snail_download_kibps")
        val SNAIL_UPLOAD_KIBPS = intPreferencesKey("snail_upload_kibps")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val THEME_SEED = stringPreferencesKey("theme_seed")
        val PURE_BLACK = booleanPreferencesKey("pure_black")
        val EINK_MODE = booleanPreferencesKey("eink_mode")
        val LAST_FOLDER_ID = stringPreferencesKey("last_folder_id")
        val LAST_FOLDER_NAME = stringPreferencesKey("last_folder_name")
        val LAST_FOLDER_STACK_SERIALIZED = stringPreferencesKey("last_folder_stack")
        val RECENT_MOVE_TARGETS = stringPreferencesKey("recent_move_targets")
        val PINNED_FOLDERS = stringPreferencesKey("pinned_folders")
        val FOLDERS_FIRST = booleanPreferencesKey("folders_first")
        val DRIVE_SORT_ORDER = stringPreferencesKey("drive_sort_order")
        val AI_SUBTITLE_LANGUAGE = stringPreferencesKey("player_ai_subtitle_language")
        val AI_SUBTITLE_ON_DEMAND = booleanPreferencesKey("player_ai_subtitle_on_demand")
        val AI_SUBTITLE_SAVED_SECONDS = longPreferencesKey("player_ai_subtitle_saved_seconds")
        val PER_FOLDER_SORT_ENABLED = booleanPreferencesKey("per_folder_sort_enabled")
        val FOLDER_SORT_ORDERS = stringPreferencesKey("folder_sort_orders")
        val LOCAL_MOUNTS = stringPreferencesKey("local_mounts")
        val GALLERY_SHOW_IMAGES = booleanPreferencesKey("gallery_show_images")
        val BATCH_RENAME = stringPreferencesKey("batch_rename")
        val VAULT_ARCHIVE_OPTIONS = stringPreferencesKey("vault_archive_options")
        val RENAME_REGEX_TEXT_MODE = booleanPreferencesKey("rename_regex_text_mode")
        val PROXY_SETTING = stringPreferencesKey("proxy_setting")
        val IGNORED_UPDATE_VERSION = stringPreferencesKey("ignored_update_version")
        val METATUBE_URL = stringPreferencesKey("metatube_url")
        val METATUBE_TOKEN = stringPreferencesKey("metatube_token")
        val TMDB_API_KEY = stringPreferencesKey("tmdb_api_key")
        val TMDB_MIRROR_URL = stringPreferencesKey("tmdb_mirror_url")
        val BANGUMI_TOKEN = stringPreferencesKey("bangumi_token")
        val BANGUMI_MIRROR_URL = stringPreferencesKey("bangumi_mirror_url")
        val NFO_METADATA_ENABLED = booleanPreferencesKey("nfo_metadata_enabled")
        val MEDIA_LIBRARY_ACTIVE_SECTION_ID = stringPreferencesKey("media_library_active_section_id")
        val MEDIA_LIBRARY_SHOW_CAROUSEL = booleanPreferencesKey("media_library_show_carousel")
        fun metaTubeUrlFor(account: String) = stringPreferencesKey("metatube_url_${accountPreferenceKey(account)}")
        fun metaTubeTokenFor(account: String) = stringPreferencesKey("metatube_token_${accountPreferenceKey(account)}")
    }

    /**
     * 主偏好 DataStore 的各个设置项都从同一份 data 流映射出来，任一偏好键写入都会让整份 Preferences 重新发射；
     * 加上 distinctUntilChanged 后，修改单个设置不会无谓唤醒其余无关收集者。
     * （高频续播进度与传输任务表已分别拆入独立的 playbackDataStore 与 downloadsDataStore。）
     */
    private fun <T> preference(read: (Preferences) -> T): Flow<T> =
        mainDataFlow.map(read).distinctUntilChanged()

    override suspend fun savePlaybackPosition(fileId: String, positionMs: Long) {
        val unchanged = synchronized(playbackCacheLock) { lastSavedPlaybackPositions[fileId] == positionMs }
        if (unchanged) return
        context.playbackDataStore.edit { preferences ->
            val key = playbackKey(fileId)
            if (preferences[key] != positionMs) {
                preferences[key] = positionMs
            }
        }
        synchronized(playbackCacheLock) {
            lastSavedPlaybackPositions[fileId] = positionMs
        }
    }

    override suspend fun getPlaybackPosition(fileId: String): Long {
        val prefs = context.playbackDataStore.data.first()
        val position = prefs[playbackKey(fileId)] ?: 0L
        synchronized(playbackCacheLock) {
            lastSavedPlaybackPositions[fileId] = position
        }
        return position
    }

    override suspend fun saveLastFolder(folderId: String, folderName: String, stackSerialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.LAST_FOLDER_ID] = folderId
            preferences[PreferencesKeys.LAST_FOLDER_NAME] = folderName
            preferences[PreferencesKeys.LAST_FOLDER_STACK_SERIALIZED] = stackSerialized
        }
    }

    override suspend fun getLastFolder(): Triple<String, String, String> {
        val prefs = context.dataStore.data.first()
        return Triple(
            prefs[PreferencesKeys.LAST_FOLDER_ID] ?: "",
            prefs[PreferencesKeys.LAST_FOLDER_NAME] ?: tr("我的网盘", "My drive", "マイドライブ", "내 드라이브", "我的雲端硬碟"),
            prefs[PreferencesKeys.LAST_FOLDER_STACK_SERIALIZED] ?: "",
        )
    }

    override val spoilerBlurFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SPOILER_BLUR_ENABLED] ?: false
    }

    override suspend fun setSpoilerBlurEnabled(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SPOILER_BLUR_ENABLED] = enabled
        }
    }

    override val autoCheckUpdatesFlow: Flow<Boolean> = preference { it[PreferencesKeys.AUTO_CHECK_UPDATES] ?: true }

    override suspend fun setAutoCheckUpdates(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_CHECK_UPDATES] = enabled
        }
    }

    override val autoDetectClipboardLinksFlow: Flow<Boolean> = preference { it[PreferencesKeys.AUTO_DETECT_CLIPBOARD_LINKS] ?: false }

    override suspend fun setAutoDetectClipboardLinks(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_DETECT_CLIPBOARD_LINKS] = enabled
        }
    }

    override val reduceMotionFlow: Flow<Boolean> = preference {
        val motion = it[PreferencesKeys.MOTION_PREFERENCE]?.takeIf { s -> s.isNotBlank() }
        if (motion != null) motion.equals("Reduced", ignoreCase = true) else (it[PreferencesKeys.REDUCE_MOTION] ?: false)
    }

    override suspend fun setReduceMotion(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.REDUCE_MOTION] = enabled
            if (enabled) {
                preferences[PreferencesKeys.MOTION_PREFERENCE] = "Reduced"
            } else if (preferences[PreferencesKeys.MOTION_PREFERENCE].equals("Reduced", ignoreCase = true)) {
                preferences.remove(PreferencesKeys.MOTION_PREFERENCE)
            }
        }
    }

    override val motionPreferenceFlow: Flow<String?> = preference {
        it[PreferencesKeys.MOTION_PREFERENCE]?.takeIf { s -> s.isNotBlank() }
            ?: if (it[PreferencesKeys.REDUCE_MOTION] == true) "Reduced" else null
    }

    override suspend fun setMotionPreference(style: String?) {
        val cleaned = style?.trim()?.takeIf { it.isNotEmpty() }
        val isReduced = cleaned.equals("Reduced", ignoreCase = true)
        cachedMainPreferences = context.dataStore.edit { preferences ->
            if (cleaned == null) preferences.remove(PreferencesKeys.MOTION_PREFERENCE)
            else preferences[PreferencesKeys.MOTION_PREFERENCE] = cleaned
            preferences[PreferencesKeys.REDUCE_MOTION] = isReduced
        }
    }

    override val predictiveBackFlow: Flow<Boolean> = preference { it[PreferencesKeys.PREDICTIVE_BACK] ?: true }

    override suspend fun setPredictiveBack(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PREDICTIVE_BACK] = enabled
        }
    }

    override val maxConcurrentDownloadsFlow: Flow<Int> = preference {
        DownloadConcurrencyDefaults.sanitize(it[PreferencesKeys.MAX_CONCURRENT_DOWNLOADS])
    }

    override suspend fun setMaxConcurrentDownloads(count: Int) {
        val clamped = DownloadConcurrencyDefaults.sanitize(count)
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.MAX_CONCURRENT_DOWNLOADS] = clamped
        }
    }

    override val hardwareDecodingFlow: Flow<Boolean> = preference { it[PreferencesKeys.HARDWARE_DECODING] ?: true }

    override suspend fun setHardwareDecoding(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.HARDWARE_DECODING] = enabled
        }
    }

    override val playbackMaxHeightFlow: Flow<Int> = preference {
        it[PreferencesKeys.PLAYBACK_MAX_HEIGHT] ?: PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT
    }

    override suspend fun setPlaybackMaxHeight(height: Int) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYBACK_MAX_HEIGHT] = height
        }
    }

    override val downloadMaxHeightFlow: Flow<Int?> = preference { it[PreferencesKeys.DOWNLOAD_MAX_HEIGHT] }

    override suspend fun setDownloadMaxHeight(height: Int?) {
        context.dataStore.edit { preferences ->
            if (height == null) preferences.remove(PreferencesKeys.DOWNLOAD_MAX_HEIGHT) else preferences[PreferencesKeys.DOWNLOAD_MAX_HEIGHT] = height
        }
    }

    override val playerSeekStepSecondsFlow: Flow<Int> =
        preference { it[PreferencesKeys.PLAYER_SEEK_STEP_SECONDS] ?: PlayerGestureDefaults.SEEK_STEP_SECONDS }

    override suspend fun setPlayerSeekStepSeconds(seconds: Int) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_SEEK_STEP_SECONDS] = seconds
        }
    }

    override val playerBoostSpeedFlow: Flow<Float> =
        preference { it[PreferencesKeys.PLAYER_BOOST_SPEED] ?: PlayerGestureDefaults.BOOST_SPEED }

    override suspend fun setPlayerBoostSpeed(speed: Float) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_BOOST_SPEED] = speed
        }
    }

    override val clipAutoExtendFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.CLIP_AUTO_EXTEND] ?: true }

    override suspend fun setClipAutoExtend(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CLIP_AUTO_EXTEND] = enabled
        }
    }

    override val clipVolumeFlow: Flow<Float> =
        preference { it[PreferencesKeys.CLIP_VOLUME]?.takeIf { v -> v.isFinite() }?.coerceIn(0f, 1f) ?: 1f }

    override val clipMutedFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.CLIP_MUTED] ?: false }

    override suspend fun setClipAudio(volume: Float, muted: Boolean) {
        val clamped = if (volume.isFinite()) volume.coerceIn(0f, 1f) else 1f
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CLIP_VOLUME] = clamped
            preferences[PreferencesKeys.CLIP_MUTED] = muted
        }
    }

    override val playerLayoutPrefsFlow: Flow<PlayerLayoutPrefs> =
        preference { decodePlayerLayoutPrefs(it[PreferencesKeys.PLAYER_LAYOUT]) }

    override suspend fun setPlayerLayoutPrefs(prefs: PlayerLayoutPrefs) {
        val encoded = encodePlayerLayoutPrefs(prefs)
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_LAYOUT] = encoded
        }
    }

    override val subtitleStylePrefsFlow: Flow<SubtitleStylePrefs> =
        preference { SubtitleStylePrefs.decodeJson(it[PreferencesKeys.SUBTITLE_STYLE]) }

    override suspend fun setSubtitleStylePrefs(prefs: SubtitleStylePrefs) {
        val encoded = prefs.sanitize().encodeJson()
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_STYLE] = encoded
        }
    }

    override val onlineSubtitlePrefsFlow: Flow<OnlineSubtitlePrefs> =
        preference { OnlineSubtitlePrefs.decode(it[PreferencesKeys.ONLINE_SUBTITLE_PREFS]) }

    override suspend fun setOnlineSubtitlePrefs(prefs: OnlineSubtitlePrefs) {
        val encoded = prefs.sanitize().encode()
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.ONLINE_SUBTITLE_PREFS] = encoded
        }
    }

    override val driveAppearancePrefsFlow: Flow<DriveAppearancePrefs> =
        preference { DriveAppearancePrefs.decodeJson(it[PreferencesKeys.DRIVE_APPEARANCE]) }

    override suspend fun setDriveAppearancePrefs(prefs: DriveAppearancePrefs) {
        val encoded = prefs.encodeJson()
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.DRIVE_APPEARANCE] = encoded
        }
    }

    override val skipFeedExitConfirmFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.SKIP_FEED_EXIT_CONFIRM] ?: false }

    override suspend fun setSkipFeedExitConfirm(skip: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SKIP_FEED_EXIT_CONFIRM] = skip
        }
    }

    override val cacheMaxBytesFlow: Flow<Long> =
        preference { (it[PreferencesKeys.CACHE_MAX_BYTES] ?: CachePolicyDefaults.DEFAULT_MAX_BYTES).coerceAtLeast(0L) }

    override suspend fun setCacheMaxBytes(bytes: Long) {
        val clamped = bytes.coerceAtLeast(0L)
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CACHE_MAX_BYTES] = clamped
        }
    }

    override val cacheMaxAgeDaysFlow: Flow<Int> =
        preference { (it[PreferencesKeys.CACHE_MAX_AGE_DAYS] ?: CachePolicyDefaults.DEFAULT_MAX_AGE_DAYS).coerceAtLeast(0) }

    override suspend fun setCacheMaxAgeDays(days: Int) {
        val clamped = days.coerceAtLeast(0)
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CACHE_MAX_AGE_DAYS] = clamped
        }
    }

    override val playbackCacheEnabledFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.PLAYBACK_CACHE_ENABLED] ?: true }

    override suspend fun setPlaybackCacheEnabled(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYBACK_CACHE_ENABLED] = enabled
        }
    }

    override val resumePlaybackEnabledFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.RESUME_PLAYBACK_ENABLED] ?: true }

    override suspend fun setResumePlaybackEnabled(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.RESUME_PLAYBACK_ENABLED] = enabled
        }
    }

    override val galleryShowImagesFlow: Flow<Boolean> =
        preference { it[PreferencesKeys.GALLERY_SHOW_IMAGES] ?: true }

    override suspend fun setGalleryShowImages(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.GALLERY_SHOW_IMAGES] = show
        }
    }

    override val folderMapOpenFlow: Flow<Boolean> = preference { it[PreferencesKeys.FOLDER_MAP_OPEN] ?: false }

    override suspend fun setFolderMapOpen(open: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.FOLDER_MAP_OPEN] = open
        }
    }

    override val folderMapPinnedFlow: Flow<Boolean> = preference { it[PreferencesKeys.FOLDER_MAP_PINNED] ?: false }

    override suspend fun setFolderMapPinned(pinned: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.FOLDER_MAP_PINNED] = pinned
        }
    }

    override val heuristicFilterFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.HEURISTIC_FILTER_ENABLED] ?: true // 默认开启启发式单视频内容筛选
    }

    override suspend fun setHeuristicFilterEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.HEURISTIC_FILTER_ENABLED] = enabled
        }
    }

    override val nameParsingFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.NAME_PARSING_ENABLED] ?: true
    }

    override suspend fun setNameParsingEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.NAME_PARSING_ENABLED] = enabled
        }
    }

    override val bundleSubtitlesFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.BUNDLE_SUBTITLES_ENABLED] ?: true
    }

    override suspend fun setBundleSubtitlesEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.BUNDLE_SUBTITLES_ENABLED] = enabled
        }
    }

    override val autoCleanNamesFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.AUTO_CLEAN_NAMES_ENABLED] ?: false
    }

    override suspend fun setAutoCleanNamesEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_CLEAN_NAMES_ENABLED] = enabled
        }
    }

    override val autoDeleteTrashedItemsFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.AUTO_DELETE_TRASHED_ITEMS_ENABLED] ?: false
    }

    override suspend fun setAutoDeleteTrashedItems(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_DELETE_TRASHED_ITEMS_ENABLED] = enabled
        }
    }

    override val showMoveToTrashBesideStarFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SHOW_MOVE_TO_TRASH_BESIDE_STAR] ?: false
    }

    override suspend fun setShowMoveToTrashBesideStar(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SHOW_MOVE_TO_TRASH_BESIDE_STAR] = show
        }
    }

    override val showCloudDownloadRemainingInAddLinkFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK] ?: true
    }

    override suspend fun setShowCloudDownloadRemainingInAddLink(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SHOW_CLOUD_DOWNLOAD_REMAINING_IN_ADD_LINK] = show
        }
    }

    override val showStorageUsagePieInAccountMenuFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU] ?: true
    }

    override suspend fun setShowStorageUsagePieInAccountMenu(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SHOW_STORAGE_USAGE_PIE_IN_ACCOUNT_MENU] = show
        }
    }

    override val driveActionMenuCustomizationFlow: Flow<String> = preference { preferences ->
        preferences[PreferencesKeys.DRIVE_ACTION_MENU_CUSTOMIZATION].orEmpty()
    }

    override suspend fun setDriveActionMenuCustomization(value: String) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            if (value.isEmpty()) preferences.remove(PreferencesKeys.DRIVE_ACTION_MENU_CUSTOMIZATION)
            else preferences[PreferencesKeys.DRIVE_ACTION_MENU_CUSTOMIZATION] = value
        }
    }

    override val settingsSyncFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SETTINGS_SYNC_ENABLED] ?: true
    }

    override suspend fun setSettingsSyncEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SETTINGS_SYNC_ENABLED] = enabled
        }
    }

    override val syncPlayHistoryFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.SYNC_PLAY_HISTORY_ENABLED] ?: true
    }

    override suspend fun setSyncPlayHistoryEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SYNC_PLAY_HISTORY_ENABLED] = enabled
        }
    }

    // 存枚举名的原始字符串，解析在主题层，数据层不依赖界面的类型。
    override val themeModeFlow: Flow<String?> = preference { it[PreferencesKeys.THEME_MODE] }

    override suspend fun setThemeMode(mode: String) {
        cachedMainPreferences = context.dataStore.edit { it[PreferencesKeys.THEME_MODE] = mode }
    }

    /** 内置主题的名字，null 表示系统取色。旧版遗留的 EINK 自动视为未指定种子色并转交 [einkModeFlow]。 */
    override val themeSeedFlow: Flow<String?> = preference {
        it[PreferencesKeys.THEME_SEED]?.takeUnless { seed -> seed.equals("EINK", ignoreCase = true) }
    }

    override suspend fun setThemeSeed(seed: String?) {
        val sanitized = seed?.takeUnless { it.equals("EINK", ignoreCase = true) }
        cachedMainPreferences = context.dataStore.edit { preferences ->
            if (sanitized == null) preferences.remove(PreferencesKeys.THEME_SEED) else preferences[PreferencesKeys.THEME_SEED] = sanitized
        }
    }

    override val pureBlackFlow: Flow<Boolean> = preference { it[PreferencesKeys.PURE_BLACK] ?: false }

    override suspend fun setPureBlack(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PURE_BLACK] = enabled
        }
    }

    override val einkModeFlow: Flow<Boolean> = preference {
        it[PreferencesKeys.EINK_MODE] ?: it[PreferencesKeys.THEME_SEED].equals("EINK", ignoreCase = true)
    }

    override suspend fun setEinkMode(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.EINK_MODE] = enabled
            if (preferences[PreferencesKeys.THEME_SEED].equals("EINK", ignoreCase = true)) {
                preferences.remove(PreferencesKeys.THEME_SEED)
            }
        }
    }

    override val driveViewModeFlow: Flow<String> = preference { preferences ->
        // 默认海报墙。旧键名沿用瀑布流时期的写法，只存了是否海报墙
        preferences[PreferencesKeys.DRIVE_VIEW_MODE]
            ?: if (preferences[PreferencesKeys.WATERFALL_VIEW_ENABLED] ?: true) "POSTER" else "LIST"
    }

    override suspend fun setDriveViewMode(mode: String) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.DRIVE_VIEW_MODE] = mode
        }
    }

    override fun driveTileSizeFlow(view: String): Flow<String> = preference { it[PreferencesKeys.driveTileSize(view)].orEmpty() }

    override suspend fun setDriveTileSize(view: String, size: String) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.driveTileSize(view)] = size
        }
    }

    override val sidebarCollapsedFlow: Flow<Boolean> = preference { it[PreferencesKeys.SIDEBAR_COLLAPSED] ?: false }

    override suspend fun setSidebarCollapsed(collapsed: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SIDEBAR_COLLAPSED] = collapsed
        }
    }

    override val showExtensionsFlow: Flow<Boolean> = preference { it[PreferencesKeys.SHOW_EXTENSIONS] ?: false }

    override suspend fun setShowExtensions(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SHOW_EXTENSIONS] = show
        }
    }

    override val clipPanelFlow: Flow<SidePanelPrefs> = preference { preferences ->
        SidePanelPrefs(
            open = preferences[PreferencesKeys.CLIP_PANEL_OPEN] ?: false,
            widthDp = preferences[PreferencesKeys.CLIP_PANEL_WIDTH],
        )
    }

    override suspend fun setClipPanelOpen(open: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CLIP_PANEL_OPEN] = open
        }
    }

    override suspend fun setClipPanelWidth(widthDp: Float) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.CLIP_PANEL_WIDTH] = widthDp
        }
    }

    override val pikpakDomainFlow: Flow<String> = preference { it[PreferencesKeys.PIKPAK_DOMAIN].orEmpty() }

    override suspend fun setPikpakDomain(root: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PIKPAK_DOMAIN] = root
        }
    }

    override val snailModeFlow: Flow<SnailMode> = preference { preferences ->
        SnailMode(
            enabled = preferences[PreferencesKeys.SNAIL_ENABLED] ?: false,
            downloadKiBps = preferences[PreferencesKeys.SNAIL_DOWNLOAD_KIBPS] ?: SnailMode.DEFAULT_DOWNLOAD_KIBPS,
            uploadKiBps = preferences[PreferencesKeys.SNAIL_UPLOAD_KIBPS] ?: SnailMode.DEFAULT_UPLOAD_KIBPS,
        )
    }

    override suspend fun setSnailMode(mode: SnailMode) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.SNAIL_ENABLED] = mode.enabled
            preferences[PreferencesKeys.SNAIL_DOWNLOAD_KIBPS] = mode.downloadKiBps
            preferences[PreferencesKeys.SNAIL_UPLOAD_KIBPS] = mode.uploadKiBps
        }
    }

    override val downloadDirPathFlow: Flow<String> = preference { preferences ->
        preferences[PreferencesKeys.DOWNLOAD_DIR_PATH] ?: ""
    }

    override suspend fun setDownloadDirPath(path: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.DOWNLOAD_DIR_PATH] = path
        }
    }

    override suspend fun getDownloadDirPath(): String {
        val prefs = context.dataStore.data.first()
        return prefs[PreferencesKeys.DOWNLOAD_DIR_PATH] ?: ""
    }

    override val askDownloadLocationFlow: Flow<Boolean> = preference { preferences ->
        preferences[PreferencesKeys.ASK_DOWNLOAD_LOCATION] ?: true
    }

    override suspend fun setAskDownloadLocation(enabled: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.ASK_DOWNLOAD_LOCATION] = enabled
        }
    }

    override suspend fun loadDownloadTasks(): String =
        context.downloadsDataStore.data.first()[DOWNLOAD_TASKS].orEmpty().also {
            if (lastSavedDownloadTasks == null) lastSavedDownloadTasks = it
        }

    override suspend fun saveDownloadTasks(serialized: String) {
        if (lastSavedDownloadTasks == serialized) return
        context.downloadsDataStore.edit { preferences ->
            if (preferences[DOWNLOAD_TASKS] != serialized) {
                preferences[DOWNLOAD_TASKS] = serialized
            }
        }
        lastSavedDownloadTasks = serialized
    }

    override suspend fun loadUploadTasks(): String =
        context.downloadsDataStore.data.first()[UPLOAD_TASKS].orEmpty().also {
            if (lastSavedUploadTasks == null) lastSavedUploadTasks = it
        }

    override suspend fun saveUploadTasks(serialized: String) {
        if (lastSavedUploadTasks == serialized) return
        context.downloadsDataStore.edit { preferences ->
            if (preferences[UPLOAD_TASKS] != serialized) {
                preferences[UPLOAD_TASKS] = serialized
            }
        }
        lastSavedUploadTasks = serialized
    }

    override suspend fun loadUploadCredentials(taskId: String): String? {
        val stored = context.downloadsDataStore.data.first()[uploadCredentialsKey(taskId)] ?: return null
        return CredentialCipher.decrypt(stored)
            ?: null.also { PikoLog.w(TAG, "Failed to decrypt upload credentials for task $taskId") }
    }

    // 密钥库不可用时加密抛出、不存明文，由调用方记下；这个会话重启后按凭据过期处理，只是重传
    override suspend fun saveUploadCredentials(taskId: String, serialized: String) {
        val sealed = CredentialCipher.encrypt(serialized)
        context.downloadsDataStore.edit { preferences ->
            preferences[uploadCredentialsKey(taskId)] = sealed
        }
    }

    override suspend fun clearUploadCredentials(taskId: String) {
        context.downloadsDataStore.edit { preferences ->
            preferences.remove(uploadCredentialsKey(taskId))
        }
    }

    override suspend fun loadOfflinePacks(): String =
        context.downloadsDataStore.data.first()[OFFLINE_PACKS].orEmpty().also {
            if (lastSavedOfflinePacks == null) lastSavedOfflinePacks = it
        }

    override suspend fun saveOfflinePacks(serialized: String) {
        if (lastSavedOfflinePacks == serialized) return
        context.downloadsDataStore.edit { preferences ->
            if (preferences[OFFLINE_PACKS] != serialized) {
                preferences[OFFLINE_PACKS] = serialized
            }
        }
        lastSavedOfflinePacks = serialized
    }

    override suspend fun loadLegacyArchivePasswords(): String =
        context.dataStore.data.first()[LEGACY_ARCHIVE_PASSWORDS].orEmpty()

    override suspend fun clearLegacyArchivePasswords() {
        context.dataStore.edit { it.remove(LEGACY_ARCHIVE_PASSWORDS) }
    }

    override val recentMoveTargetsFlow: Flow<String> = preference { it[PreferencesKeys.RECENT_MOVE_TARGETS].orEmpty() }

    override suspend fun saveRecentMoveTargets(serialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.RECENT_MOVE_TARGETS] = serialized
        }
    }

    override val pinnedFoldersFlow: Flow<String> = preference { it[PreferencesKeys.PINNED_FOLDERS].orEmpty() }

    override suspend fun savePinnedFolders(serialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PINNED_FOLDERS] = serialized
        }
    }

    override val foldersFirstFlow: Flow<Boolean> = preference { it[PreferencesKeys.FOLDERS_FIRST] ?: true }

    override suspend fun setFoldersFirst(enabled: Boolean) {
        context.dataStore.edit { preferences -> preferences[PreferencesKeys.FOLDERS_FIRST] = enabled }
    }

    override val driveSortOrderFlow: Flow<String> = preference {
        it[PreferencesKeys.DRIVE_SORT_ORDER]?.takeIf { v -> v.isNotBlank() } ?: "TIME_DESC"
    }

    override suspend fun setDriveSortOrder(order: String) {
        val value = order.ifBlank { "TIME_DESC" }
        context.dataStore.edit { preferences -> preferences[PreferencesKeys.DRIVE_SORT_ORDER] = value }
    }

    override val aiSubtitleLanguageFlow: Flow<String> = preference {
        it[PreferencesKeys.AI_SUBTITLE_LANGUAGE].orEmpty()
    }

    override suspend fun setAiSubtitleLanguage(language: String) {
        context.dataStore.edit { preferences -> preferences[PreferencesKeys.AI_SUBTITLE_LANGUAGE] = language }
    }

    override val aiSubtitleOnDemandFlow: Flow<Boolean> = preference {
        it[PreferencesKeys.AI_SUBTITLE_ON_DEMAND] ?: true
    }

    override suspend fun setAiSubtitleOnDemand(enabled: Boolean) {
        context.dataStore.edit { preferences -> preferences[PreferencesKeys.AI_SUBTITLE_ON_DEMAND] = enabled }
    }

    override val aiSubtitleSavedSecondsFlow: Flow<Long> = preference {
        (it[PreferencesKeys.AI_SUBTITLE_SAVED_SECONDS] ?: 0L).coerceAtLeast(0L)
    }

    override suspend fun addAiSubtitleSavedSeconds(deltaSeconds: Long) {
        if (deltaSeconds <= 0L) return
        context.dataStore.edit { preferences ->
            val current = (preferences[PreferencesKeys.AI_SUBTITLE_SAVED_SECONDS] ?: 0L).coerceAtLeast(0L)
            preferences[PreferencesKeys.AI_SUBTITLE_SAVED_SECONDS] = current + deltaSeconds
        }
    }

    override val perFolderSortFlow: Flow<Boolean> = preference { it[PreferencesKeys.PER_FOLDER_SORT_ENABLED] ?: false }

    override suspend fun setPerFolderSort(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PER_FOLDER_SORT_ENABLED] = enabled
        }
    }

    override val folderSortOrdersFlow: Flow<String> = preference { it[PreferencesKeys.FOLDER_SORT_ORDERS].orEmpty() }

    override suspend fun saveFolderSortOrders(serialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.FOLDER_SORT_ORDERS] = serialized
        }
    }

    override val localMountsFlow: Flow<String> = preference { it[PreferencesKeys.LOCAL_MOUNTS].orEmpty() }
    override suspend fun saveLocalMounts(serialized: String) {
        context.dataStore.edit { it[PreferencesKeys.LOCAL_MOUNTS] = serialized }
    }

    override val batchRenameFlow: Flow<String> = preference { it[PreferencesKeys.BATCH_RENAME].orEmpty() }

    override suspend fun saveBatchRename(serialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.BATCH_RENAME] = serialized
        }
    }

    override val vaultArchiveOptionsFlow: Flow<String> = preference { it[PreferencesKeys.VAULT_ARCHIVE_OPTIONS].orEmpty() }

    override suspend fun saveVaultArchiveOptions(serialized: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.VAULT_ARCHIVE_OPTIONS] = serialized
        }
    }

    override val renameRegexTextModeFlow: Flow<Boolean> = preference { it[PreferencesKeys.RENAME_REGEX_TEXT_MODE] ?: false }

    override suspend fun setRenameRegexTextMode(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.RENAME_REGEX_TEXT_MODE] = enabled
        }
    }

    override val proxySettingFlow: Flow<ProxySetting> =
        preference { ProxySetting.decode(it[PreferencesKeys.PROXY_SETTING].orEmpty()) }

    override suspend fun saveProxySetting(setting: ProxySetting) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.PROXY_SETTING] = setting.encode()
        }
    }

    override suspend fun getIgnoredUpdateVersion(): String? =
        context.dataStore.data.first()[PreferencesKeys.IGNORED_UPDATE_VERSION]

    override suspend fun setIgnoredUpdateVersion(version: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.IGNORED_UPDATE_VERSION] = version
        }
    }

    override val saveAsReferenceFlow: Flow<Boolean> = preference { it[PreferencesKeys.SAVE_AS_REFERENCE] ?: false }
    override suspend fun setSaveAsReference(enabled: Boolean) {
        context.dataStore.edit { it[PreferencesKeys.SAVE_AS_REFERENCE] = enabled }
    }

    override val metaTubeUrlFlow: Flow<String> = preference { it[PreferencesKeys.METATUBE_URL].orEmpty() }

    override suspend fun setMetaTubeUrl(url: String) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.METATUBE_URL] = url
        }
    }

    override fun metaTubeUrlFlowFor(account: String): Flow<String> {
        if (account.isBlank()) return flowOf("")
        val key = PreferencesKeys.metaTubeUrlFor(account)
        return preference { it[key].orEmpty() }
    }

    override suspend fun setMetaTubeUrlFor(account: String, url: String) {
        if (account.isBlank()) return
        val key = PreferencesKeys.metaTubeUrlFor(account)
        context.dataStore.edit { preferences ->
            if (url.isEmpty()) preferences.remove(key) else preferences[key] = url
        }
    }

    // 与解压密码同样加密存放；解不开（密钥库被清）当作没填
    override val metaTubeTokenFlow: Flow<String> = preference { it[PreferencesKeys.METATUBE_TOKEN] }.map { stored ->
        if (stored.isNullOrEmpty()) {
            ""
        } else {
            CredentialCipher.decrypt(stored)
                ?: "".also { PikoLog.w(TAG, "Failed to decrypt MetaTube token; treating as unset") }
        }
    }

    // 加密失败时不存，宁可让用户再填一次，也不落明文
    override suspend fun setMetaTubeToken(token: String) {
        val sealed = if (token.isEmpty()) {
            ""
        } else {
            runCatching { CredentialCipher.encrypt(token) }
                .onFailure { PikoLog.w(TAG, "Failed to encrypt MetaTube token; skipping save", it) }
                .getOrNull() ?: return
        }
        context.dataStore.edit { preferences ->
            if (sealed.isEmpty()) preferences.remove(PreferencesKeys.METATUBE_TOKEN) else preferences[PreferencesKeys.METATUBE_TOKEN] = sealed
        }
    }

    override fun metaTubeTokenFlowFor(account: String): Flow<String> {
        if (account.isBlank()) return flowOf("")
        val key = PreferencesKeys.metaTubeTokenFor(account)
        return preference { it[key] }.map { stored ->
            if (stored.isNullOrEmpty()) {
                ""
            } else {
                CredentialCipher.decrypt(stored)
                    ?: "".also { PikoLog.w(TAG, "Failed to decrypt per-account MetaTube token; treating as unset") }
            }
        }
    }

    override suspend fun setMetaTubeTokenFor(account: String, token: String) {
        if (account.isBlank()) return
        val sealed = if (token.isEmpty()) {
            ""
        } else {
            runCatching { CredentialCipher.encrypt(token) }
                .onFailure { PikoLog.w(TAG, "Failed to encrypt per-account MetaTube token; skipping save", it) }
                .getOrNull() ?: return
        }
        val key = PreferencesKeys.metaTubeTokenFor(account)
        context.dataStore.edit { preferences ->
            if (sealed.isEmpty()) preferences.remove(key) else preferences[key] = sealed
        }
    }

    override val tmdbApiKeyFlow: Flow<String> = preference { it[PreferencesKeys.TMDB_API_KEY] }.map { stored ->
        if (stored.isNullOrEmpty()) {
            ""
        } else {
            CredentialCipher.decrypt(stored)
                ?: "".also { PikoLog.w(TAG, "Failed to decrypt TMDB API key; treating as unset") }
        }
    }.distinctUntilChanged()

    override suspend fun setTmdbApiKey(apiKey: String) {
        val sealed = if (apiKey.isEmpty()) {
            ""
        } else {
            runCatching { CredentialCipher.encrypt(apiKey) }
                .onFailure { PikoLog.w(TAG, "Failed to encrypt TMDB API key; skipping save", it) }
                .getOrNull() ?: return
        }
        context.dataStore.edit { preferences ->
            if (sealed.isEmpty()) preferences.remove(PreferencesKeys.TMDB_API_KEY) else preferences[PreferencesKeys.TMDB_API_KEY] = sealed
        }
    }

    override val tmdbMirrorUrlFlow: Flow<String> = preference { it[PreferencesKeys.TMDB_MIRROR_URL].orEmpty() }
    override suspend fun setTmdbMirrorUrl(url: String) {
        context.dataStore.edit { preferences ->
            if (url.isEmpty()) preferences.remove(PreferencesKeys.TMDB_MIRROR_URL) else preferences[PreferencesKeys.TMDB_MIRROR_URL] = url
        }
    }

    override val bangumiTokenFlow: Flow<String> = preference { it[PreferencesKeys.BANGUMI_TOKEN] }.map { stored ->
        if (stored.isNullOrEmpty()) {
            ""
        } else {
            CredentialCipher.decrypt(stored)
                ?: "".also { PikoLog.w(TAG, "Failed to decrypt Bangumi token; treating as unset") }
        }
    }.distinctUntilChanged()

    override suspend fun setBangumiToken(token: String) {
        val sealed = if (token.isEmpty()) {
            ""
        } else {
            runCatching { CredentialCipher.encrypt(token) }
                .onFailure { PikoLog.w(TAG, "Failed to encrypt Bangumi token; skipping save", it) }
                .getOrNull() ?: return
        }
        context.dataStore.edit { preferences ->
            if (sealed.isEmpty()) preferences.remove(PreferencesKeys.BANGUMI_TOKEN) else preferences[PreferencesKeys.BANGUMI_TOKEN] = sealed
        }
    }

    override val bangumiMirrorUrlFlow: Flow<String> = preference { it[PreferencesKeys.BANGUMI_MIRROR_URL].orEmpty() }
    override suspend fun setBangumiMirrorUrl(url: String) {
        context.dataStore.edit { preferences ->
            if (url.isEmpty()) preferences.remove(PreferencesKeys.BANGUMI_MIRROR_URL) else preferences[PreferencesKeys.BANGUMI_MIRROR_URL] = url
        }
    }

    override val nfoMetadataEnabledFlow: Flow<Boolean> = preference { it[PreferencesKeys.NFO_METADATA_ENABLED] ?: true }
    override suspend fun setNfoMetadataEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.NFO_METADATA_ENABLED] = enabled
        }
    }

    override val mediaLibraryActiveSectionIdFlow: StateFlow<String?> =
        preference { it[PreferencesKeys.MEDIA_LIBRARY_ACTIVE_SECTION_ID]?.takeIf(String::isNotBlank) }
            .stateIn(
                scope = stateScope,
                started = SharingStarted.Eagerly,
                initialValue = cachedMainPreferences?.get(PreferencesKeys.MEDIA_LIBRARY_ACTIVE_SECTION_ID)?.takeIf(String::isNotBlank),
            )

    override suspend fun setMediaLibraryActiveSectionId(sectionId: String?) {
        val cleaned = sectionId?.trim()?.takeIf { it.isNotEmpty() }
        cachedMainPreferences = context.dataStore.edit { preferences ->
            if (cleaned == null) preferences.remove(PreferencesKeys.MEDIA_LIBRARY_ACTIVE_SECTION_ID)
            else preferences[PreferencesKeys.MEDIA_LIBRARY_ACTIVE_SECTION_ID] = cleaned
        }
    }

    override val mediaLibraryShowCarouselFlow: StateFlow<Boolean> =
        preference { it[PreferencesKeys.MEDIA_LIBRARY_SHOW_CAROUSEL] ?: false }
            .stateIn(
                scope = stateScope,
                started = SharingStarted.Eagerly,
                initialValue = cachedMainPreferences?.get(PreferencesKeys.MEDIA_LIBRARY_SHOW_CAROUSEL) ?: false,
            )

    override suspend fun setMediaLibraryShowCarousel(show: Boolean) {
        cachedMainPreferences = context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.MEDIA_LIBRARY_SHOW_CAROUSEL] = show
        }
    }
}
