package dev.piko.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.ui.components.PikoTextField
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 媒体元数据来源的界面配置槽位：在保留现有 MetaTube 配置的基础上，
 * 为 TMDB、Bangumi 与本地 .nfo 开关提供统一的设置入口。
 */
@Immutable
data class MetadataSourcesUiConfig(
    val tmdbApiKey: String = "",
    val tmdbBaseUrl: String = "",
    val bangumiToken: String = "",
    val bangumiBaseUrl: String = "",
    val nfoEnabled: Boolean = true,
)

/**
 * 校验元数据来源自定义镜像地址：允许留空（使用官方默认地址），非空时必须以 http:// 或 https:// 开头。
 */
internal fun isValidMetadataBaseUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.isEmpty() || trimmed.startsWith("http://") || trimmed.startsWith("https://")
}

internal fun tmdbSummary(config: MetadataSourcesUiConfig): String {
    val hasKey = config.tmdbApiKey.isNotBlank()
    val customUrl = config.tmdbBaseUrl.trim()
    return when {
        !hasKey -> tr(
            "未配置，用于刮削影视与剧集海报及简介",
            "Not configured; scrapes movie and TV posters and overviews",
            "未設定（映画やドラマのポスターとあらすじを取得）",
            "미설정 (영화 및 TV 포스터와 줄거리 수집)",
            "未設定，用於刮削影視與劇集海報及簡介",
        )
        customUrl.isNotEmpty() -> tr(
            "已配置密钥，自定义镜像 $customUrl",
            "API key configured, custom mirror $customUrl",
            "APIキー設定済み、カスタムミラー $customUrl",
            "API 키 설정됨, 사용자 지정 미러 $customUrl",
            "已設定金鑰，自訂鏡像 $customUrl",
        )
        else -> tr(
            "已配置密钥，使用默认接口",
            "API key configured, using default endpoint",
            "APIキー設定済み、既定エンドポイントを使用",
            "API 키 설정됨, 기본 엔드포인트 사용",
            "已設定金鑰，使用預設介面",
        )
    }
}

internal fun bangumiSummary(config: MetadataSourcesUiConfig): String {
    val hasToken = config.bangumiToken.isNotBlank()
    val customUrl = config.bangumiBaseUrl.trim()
    return when {
        hasToken && customUrl.isNotEmpty() -> tr(
            "已配置令牌，自定义镜像 $customUrl",
            "Access token configured, custom mirror $customUrl",
            "トークン設定済み、カスタムミラー $customUrl",
            "토큰 설정됨, 사용자 지정 미러 $customUrl",
            "已設定權杖，自訂鏡像 $customUrl",
        )
        hasToken -> tr(
            "已配置令牌，使用默认接口",
            "Access token configured, using default endpoint",
            "トークン設定済み、既定エンドポイントを使用",
            "토큰 설정됨, 기본 엔드포인트 사용",
            "已設定權杖，使用預設介面",
        )
        customUrl.isNotEmpty() -> tr(
            "未设置令牌，自定义镜像 $customUrl",
            "No token set, custom mirror $customUrl",
            "トークン未設定、カスタムミラー $customUrl",
            "토큰 미설정, 사용자 지정 미러 $customUrl",
            "未設定權杖，自訂鏡像 $customUrl",
        )
        else -> tr(
            "使用默认公开接口，可按需填写令牌或镜像地址",
            "Uses default public endpoint; add a token or mirror if needed",
            "既定の公開APIを使用（必要に応じてトークンやミラーを設定）",
            "기본 공개 API 사용 (필요 시 토큰 또는 미러 입력)",
            "使用預設公開介面，可依需求填寫權杖或鏡像位址",
        )
    }
}

internal fun matchesMetadataSourceQuery(searchQuery: String): Boolean = matchesSettingsQuery(
    searchQuery,
    "元数据来源",
    "元数据",
    "刮削",
    "MetaTube",
    "TMDB",
    "Bangumi",
    "bgm",
    "nfo",
    ".nfo",
    "Kodi",
    "Emby",
    "Jellyfin",
    "番号",
    "影视",
    "动漫",
    "Metadata",
    "scrape",
    "catalog",
    "メタデータ",
    "메타데이터",
    "中繼資料",
)

@Composable
internal fun MetadataSourcesSettingsGroup(
    searchQuery: String,
    metaTubeAvailable: Boolean,
    metaTubeUrl: String,
    onOpenMetaTube: () -> Unit,
    config: MetadataSourcesUiConfig,
    onConfigChange: (MetadataSourcesUiConfig) -> Unit,
    onTestTmdb: (suspend (apiKey: String, baseUrl: String) -> Result<String>)? = null,
    onTestBangumi: (suspend (token: String, baseUrl: String) -> Result<String>)? = null,
) {
    var showTmdbDialog by remember { mutableStateOf(false) }
    var showBangumiDialog by remember { mutableStateOf(false) }

    if (showTmdbDialog) {
        TmdbSettingsDialog(
            currentApiKey = config.tmdbApiKey,
            currentBaseUrl = config.tmdbBaseUrl,
            onTestConnection = onTestTmdb,
            onSave = { apiKey, baseUrl ->
                showTmdbDialog = false
                onConfigChange(config.copy(tmdbApiKey = apiKey, tmdbBaseUrl = baseUrl))
            },
            onDismiss = { showTmdbDialog = false },
        )
    }
    if (showBangumiDialog) {
        BangumiSettingsDialog(
            currentToken = config.bangumiToken,
            currentBaseUrl = config.bangumiBaseUrl,
            onTestConnection = onTestBangumi,
            onSave = { token, baseUrl ->
                showBangumiDialog = false
                onConfigChange(config.copy(bangumiToken = token, bangumiBaseUrl = baseUrl))
            },
            onDismiss = { showBangumiDialog = false },
        )
    }

    fun match(vararg terms: String): Boolean = matchesSettingsQuery(searchQuery, *terms)

    val matchMetaTube = metaTubeAvailable && match("MetaTube", "番号", "catalog", "刮削", "元数据", "作品番号", "품번")
    val matchTmdb = match("TMDB", "影视", "电影", "剧集", "刮削", "元数据", "movie", "tv", "metadata")
    val matchBangumi = match("Bangumi", "bgm", "动漫", "番剧", "刮削", "元数据", "anime", "metadata")
    val matchNfo = match("nfo", ".nfo", "本地", "Kodi", "Emby", "Jellyfin", "元数据", "metadata")

    if (!matchMetaTube && !matchTmdb && !matchBangumi && !matchNfo) return

    SettingsGroup(tr("元数据来源", "Metadata sources", "メタデータソース", "메타데이터 소스", "中繼資料來源")) {
        if (matchMetaTube) {
            SettingsNavigationRow(
                icon = Icons.Outlined.TravelExplore,
                title = "MetaTube",
                supporting = metaTubeUrl.ifBlank {
                    tr(
                        "未配置，按番号命名与刮削时不包含片名与海报",
                        "Not configured; catalog titles and posters omitted",
                        "未設定（作品番号のタイトルとポスターを取得しません）",
                        "미설정 (품번 제목과 포스터 제외)",
                        "未設定，依番號命名與刮削時不包含片名與海報",
                    )
                },
                onClick = onOpenMetaTube,
                trailingIcon = null,
            )
        }
        if (matchTmdb) {
            SettingsNavigationRow(
                icon = Icons.Outlined.Movie,
                title = "TMDB",
                supporting = tmdbSummary(config),
                onClick = { showTmdbDialog = true },
                trailingIcon = null,
            )
        }
        if (matchBangumi) {
            SettingsNavigationRow(
                icon = Icons.Outlined.LiveTv,
                title = "Bangumi",
                supporting = bangumiSummary(config),
                onClick = { showBangumiDialog = true },
                trailingIcon = null,
            )
        }
        if (matchNfo) {
            SettingsSwitchRow(
                icon = Icons.Outlined.Description,
                title = tr("读取本地 .nfo 元数据", "Read local .nfo metadata", "ローカル .nfo メタデータを読み込む", "로컬 .nfo 메타데이터 읽기", "讀取本機 .nfo 中繼資料"),
                supporting = tr(
                    "优先解析目录中现有的 Kodi、Emby 与 Jellyfin 风格 .nfo 文件",
                    "Prefer existing Kodi, Emby and Jellyfin .nfo sidecar files in folders",
                    "フォルダー内の Kodi、Emby、Jellyfin 形式の .nfo ファイルを優先して解析",
                    "폴더 내 기존 Kodi, Emby 및 Jellyfin 형식의 .nfo 파일을 우선 분석",
                    "優先解析目錄中現有的 Kodi、Emby 與 Jellyfin 風格 .nfo 檔案",
                ),
                checked = config.nfoEnabled,
                onCheckedChange = { enabled -> onConfigChange(config.copy(nfoEnabled = enabled)) },
            )
        }
    }
}

internal fun formatConnectionTestFailure(error: Throwable): String {
    val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error::class.simpleName.orEmpty()
    return tr(
        "连接失败：$detail",
        "Connection failed: $detail",
        "接続に失敗しました：$detail",
        "연결 실패: $detail",
        "連線失敗：$detail",
    )
}

internal fun tmdbSetupGuide(): String = tr(
    "前往 themoviedb.org，依次打开设置、API、创建，务必选择免费的 Developer（个人开发者）而非付费的 Commercial。支持 v3 API 密钥或 v4 读访问令牌，留空则不启用 TMDB。",
    "On themoviedb.org, open Settings, API, Create, and choose the free Developer option rather than the paid Commercial plan. Supports a v3 API key or v4 Read Access Token; leave empty to disable TMDB.",
    "themoviedb.org で設定、API、作成の順に開き、有料の Commercial ではなく無料の Developer を選択してください。v3 API キーまたは v4 リードアクセストークンに対応し、空欄にすると TMDB は無効になります。",
    "themoviedb.org에서 설정, API, 생성으로 이동해 유료 Commercial 대신 무료 Developer를 선택하세요. v3 API 키 또는 v4 읽기 액세스 토큰을 지원하며, 비워 두면 TMDB를 사용하지 않습니다.",
    "前往 themoviedb.org，依序開啟設定、API、建立，務必選擇免費的 Developer（個人開發者）而非付費的 Commercial。支援 v3 API 金鑰或 v4 讀取存取權杖，留空則不啟用 TMDB。",
)

internal fun tmdbAttributionText(): String = tr(
    "本应用使用 TMDB API，但未经 TMDB 认可或认证。",
    "This product uses the TMDB API but is not endorsed or certified by TMDB.",
    "本アプリは TMDB API を使用していますが、TMDB による承認または認定は受けていません。",
    "이 앱은 TMDB API를 사용하지만 TMDB의 보증이나 인증을 받지 않았습니다.",
    "本應用程式使用 TMDB API，但未經 TMDB 認可或認證。",
)

@Composable
internal fun TmdbSettingsDialog(
    currentApiKey: String,
    currentBaseUrl: String,
    onSave: (apiKey: String, baseUrl: String) -> Unit,
    onDismiss: () -> Unit,
    onTestConnection: (suspend (apiKey: String, baseUrl: String) -> Result<String>)? = null,
) {
    var apiKey by remember { mutableStateOf(currentApiKey) }
    var baseUrl by remember { mutableStateOf(currentBaseUrl) }
    var testResult by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var testing by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val trimmedApiKey = apiKey.trim()
    val trimmedBaseUrl = baseUrl.trim()
    val urlInvalid = !isValidMetadataBaseUrl(trimmedBaseUrl)

    SettingsInputDialog(
        icon = Icons.Outlined.Movie,
        title = "TMDB",
        description = tmdbSetupGuide(),
        footer = tmdbAttributionText(),
        onSave = {
            testing?.cancel()
            onSave(trimmedApiKey, trimmedBaseUrl)
        },
        saveEnabled = !urlInvalid,
        onDismiss = {
            testing?.cancel()
            onDismiss()
        },
    ) {
        PikoTextField(
            value = apiKey,
            onValueChange = { apiKey = it; testResult = null },
            label = tr("API 密钥或读访问令牌", "API key or read access token", "API キーまたはトークン", "API 키 또는 읽기 토큰", "API 金鑰或讀取權杖"),
            placeholder = "v3 API Key / v4 Read Access Token",
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        PikoTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it; testResult = null },
            label = tr("自定义镜像地址（可选）", "Custom mirror URL (optional)", "カスタムミラー URL（任意）", "사용자 지정 미러 주소 (선택)", "自訂鏡像位址（選填）"),
            placeholder = "https://api.themoviedb.org/3",
            isError = urlInvalid,
            supportingText = tr(
                "留空使用官方接口；填写时需以 http:// 或 https:// 开头",
                "Leave empty for official endpoint; must start with http:// or https://",
                "空欄で公式 API を使用。入力時は http:// または https:// で始めてください",
                "비워 두면 공식 API 사용, 입력 시 http:// 또는 https://로 시작",
                "留空使用官方介面；填寫時須以 http:// 或 https:// 開頭",
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        if (onTestConnection != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        testing?.cancel()
                        testResult = null
                        testing = scope.launch {
                            try {
                                testResult = onTestConnection(trimmedApiKey, trimmedBaseUrl).fold(
                                    onSuccess = { message -> message to false },
                                    onFailure = { err -> formatConnectionTestFailure(err) to true },
                                )
                            } finally {
                                testing = null
                            }
                        }
                    },
                    enabled = trimmedApiKey.isNotEmpty() && !urlInvalid && testing == null,
                ) {
                    Text(
                        if (testing != null) {
                            tr("正在测试", "Testing", "テスト中", "테스트 중", "正在測試")
                        } else {
                            tr("测试连接", "Test connection", "接続をテスト", "연결 테스트", "測試連線")
                        },
                    )
                }
                testResult?.let { (message, isError) ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun BangumiSettingsDialog(
    currentToken: String,
    currentBaseUrl: String,
    onSave: (token: String, baseUrl: String) -> Unit,
    onDismiss: () -> Unit,
    onTestConnection: (suspend (token: String, baseUrl: String) -> Result<String>)? = null,
) {
    var token by remember { mutableStateOf(currentToken) }
    var baseUrl by remember { mutableStateOf(currentBaseUrl) }
    var testResult by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var testing by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val trimmedToken = token.trim()
    val trimmedBaseUrl = baseUrl.trim()
    val urlInvalid = !isValidMetadataBaseUrl(trimmedBaseUrl)

    SettingsInputDialog(
        icon = Icons.Outlined.LiveTv,
        title = "Bangumi",
        description = tr(
            "用于刮削动漫作品的中文标题、分集与演职信息。公开接口无需令牌，填写访问令牌可读取更多条目。",
            "Scrapes anime titles, episodes and cast info. Public API works without a token; add an access token for broader access.",
            "アニメのタイトル、エピソード、キャスト情報を取得します。公開 API はトークン不要ですが、入力すると取得範囲が広がります。",
            "애니메이션 제목, 회차 및 출연진 정보를 수집합니다. 공개 API는 토큰 없이 동작하며, 토큰을 입력하면 더 많은 항목에 접근할 수 있습니다.",
            "用於刮削動漫作品的中文標題、分集與演職資訊。公開介面無須權杖，填寫存取權杖可讀取更多條目。",
        ),
        onSave = {
            testing?.cancel()
            onSave(trimmedToken, trimmedBaseUrl)
        },
        saveEnabled = !urlInvalid,
        onDismiss = {
            testing?.cancel()
            onDismiss()
        },
    ) {
        PikoTextField(
            value = token,
            onValueChange = { token = it; testResult = null },
            label = tr("访问令牌（可选）", "Access token (optional)", "アクセストークン（任意）", "액세스 토큰 (선택)", "存取權杖（選填）"),
            supportingText = tr(
                "留空时仅使用公开接口",
                "Uses public endpoint only when left empty",
                "空欄時は公開 API のみを使用",
                "비워 두면 공개 API만 사용",
                "留空時僅使用公開介面",
            ),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        PikoTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it; testResult = null },
            label = tr("自定义镜像地址（可选）", "Custom mirror URL (optional)", "カスタムミラー URL（任意）", "사용자 지정 미러 주소 (선택)", "自訂鏡像位址（選填）"),
            placeholder = "https://api.bgm.tv",
            isError = urlInvalid,
            supportingText = tr(
                "留空使用官方接口；填写时需以 http:// 或 https:// 开头",
                "Leave empty for official endpoint; must start with http:// or https://",
                "空欄で公式 API を使用。入力時は http:// または https:// で始めてください",
                "비워 두면 공식 API 사용, 입력 시 http:// 또는 https://로 시작",
                "留空使用官方介面；填寫時須以 http:// 或 https:// 開頭",
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        if (onTestConnection != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        testing?.cancel()
                        testResult = null
                        testing = scope.launch {
                            try {
                                testResult = onTestConnection(trimmedToken, trimmedBaseUrl).fold(
                                    onSuccess = { message -> message to false },
                                    onFailure = { err -> formatConnectionTestFailure(err) to true },
                                )
                            } finally {
                                testing = null
                            }
                        }
                    },
                    enabled = !urlInvalid && testing == null,
                ) {
                    Text(
                        if (testing != null) {
                            tr("正在测试", "Testing", "テスト中", "테스트 중", "正在測試")
                        } else {
                            tr("测试连接", "Test connection", "接続をテスト", "연결 테스트", "測試連線")
                        },
                    )
                }
                testResult?.let { (message, isError) ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
