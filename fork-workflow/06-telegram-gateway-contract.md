# 06 · Telegram 频道挂载对网关的最小接口契约

fork 侧（Android 端）只做“把频道投影成本机挂载”，Telegram 会话、限流、剧集解析都在网关。
本文固定两端之间的 JSON 与路径约定；改这里必须同时改 `app/src/test/kotlin/dev/piko/fork/telegram/` 的测试。

## 1. 挂载根

| 项目 | 值 |
| --- | --- |
| 形态 | `tg://telegram/<channelId>` |
| 例子 | `tg://telegram/-1001234567890` |
| 语义 | 只读挂载；`channelId` 是 Telegram 频道的数字 id（含负数前缀） |
| 播放 | 本地路径解析为 `GET /api/v1/media/{mediaId}/content` 的直链，播放器自带 Range 协商 |

根里不写网关地址：换网关后仍能认出同一个频道，避免旧挂载失效。

## 2. 认证

所有请求带 `?token=<access token>`（查询参数，播放器数据源无法附加请求头）。
令牌无效返回 `401`，fork 端按普通错误提示，不重试。

## 3. 接口

### 3.1 登记频道

```
POST /api/v1/mounts?token=...
Content-Type: application/json

{"channel": "@username"}
```

成功 `200`：

```json
{"channelId": "-1001234567890", "title": "示例频道"}
```

- `channel` 允许 `@username`、`-100...` 数字 id、`https://t.me/...` 链接，由网关归一化。
- `channelId` 必填，是后续列目录的根节点 id；`title` 用作挂载显示名。

### 3.2 列目录

```
GET /api/v1/fs/{nodeId}/children?token=...
```

成功 `200`：

```json
{
  "items": [
    {"id": "season:1", "name": "剧集", "kind": "folder"},
    {"id": "media:1", "name": "E01.mkv", "kind": "file", "size": 734003200, "mimeType": "video/x-matroska"}
  ]
}
```

- `kind` 只区分 `folder` / `file`；排序由网关决定（建议目录在前，再按名字或集数）。
- `id` 只需在 `nodeId` 范围内唯一且稳定；fork 端按“路径段名字 → id”缓存。
- 根节点的 `nodeId` 就是挂载时拿到的 `channelId`。

### 3.3 播放

```
GET /api/v1/media/{mediaId}/content?token=...
```

- 支持 `Range`：返回 `206` + `Content-Range`；不支持的实现至少要返回 `200` 全量。
- 允许 `302` 跳转到 CDN 直链，播放器跟随跳转。
- fork 端不下载、不转封装，直接把该地址交给播放器。

## 4. 错误约定

| 状态 | 含义 | fork 端表现 |
| --- | --- | --- |
| `401` | 令牌错误 | 对话框内显示网关给的 message |
| `404` | 频道/节点已删除 | 目录列空或提示“目录不存在” |
| `429` | 网关限流 | 显示“稍后重试”，不自动重试 |
| `5xx` | 网关故障 | 显示“读取 Telegram 目录失败” |

## 5. 兼容性

- fork 端忽略未知字段（`ignoreUnknownKeys`），网关可以先行加字段。
- 新增来源（网盘转存、机器人会话等）时另立契约文档，不改本文的既有字段含义。

## 6. 实现注记（fork 端）

- 挂载树里的 `Location` id 由 `TelegramPath` 生成：段内 `%`、`/`、`:`、`\` 分别转义为 `%25`、`%2F`、`%3A`、`%5C`，因为上层 `LocalLocation` 禁止这些字符出现在段里。
- 展示名始终是网关给的原始 `name`；只有“含冒号或斜杠的文件名”在上层面包屑里会显示转义形式（例如 `S01%3AE01%2F花絮.mkv`），这是已知限制。
- 每次列目录都会请求当前 `nodeId`；缓存只用于“路径段名字 → id”的逐段解析，避免重复向网关要父级目录。
- 播放地址直接是第 3.3 节接口的完整 URL（含 `token`），播放器按 http(s) 处理，不走本机文件系统。
- Android 播放器默认把“本地挂载”的播放路径当本机文件（转 `content://` 或直接开文件），因此 fork 在
  `MediampVideoPlayerScreen` 的本地路径判定处放行 http(s)（白名单 4 行）；`MpvPlaybackBackend.localUri`
  本来就对非 `content:` 的原样返回，mpv 可直接打开网关直链。
