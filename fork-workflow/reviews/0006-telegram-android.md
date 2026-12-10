# 评分记录 0006 · Android 端 Telegram 频道挂载（网关契约 v1）

- 范围：
  - 新增 `app/src/main/kotlin/dev/piko/fork/telegram/`：`TelegramFileAccess.kt`（113 行）、`TelegramGateway.kt`（61 行）、`TelegramGatewayClient.kt`（188 行）、`TelegramMountAccess.kt`（49 行）、`TelegramMountEntry.kt`（234 行）
  - 新增 `app/src/test/kotlin/dev/piko/fork/telegram/TelegramFileAccessTest.kt`（134 行，7 个用例）
  - 新增契约文档 `fork-workflow/06-telegram-gateway-contract.md`
  - 修改上游（白名单内，见 `allowlist.txt`）：`app/src/main/kotlin/dev/piko/PikoApplication.kt` +12/−1、`app/src/main/kotlin/dev/piko/platform/AndroidPikoPlatform.kt` +4/−1、`app/src/main/kotlin/dev/piko/ui/screens/player/MediampVideoPlayerScreen.kt` +1/−1
- 评审人：AI（lead）
- 日期：2026-12-10
- 提交：`fork/android` 上的实现提交（合并前记录）

## 前置验证

| 项 | 结论 | 证据 |
| --- | --- | --- |
| 单元测试 | 通过 7/7 | `:app:testDebugUnitTest --tests "dev.piko.fork.telegram.*"` → `BUILD SUCCESSFUL`；覆盖根目录映射、id 反解、子目录缓存、播放直链、probe 命中/缺失、挂载根校验、冒号斜杠转义、直链识别 |
| Android 编译 | 通过 | `:app:compileDebugKotlin`（JDK 21、`-Ppiko.enableAndroid=true`）随 test 任务一并成功 |
| 改动边界 | 通过 | `check-diff.ps1`：上游改动 3 个文件，均在白名单预算内 |
| 机械评分 | 通过 | `score-kotlin.ps1`：5 个文件全部满足硬指标（最大嵌套 5、最长函数 45 行、最长文件 234 行） |
| 上游同步预演 | 无冲突 | `sync-upstream.ps1 -Rehearse`：本地领先 1、上游领先 0，无需同步 |
| 阶段 0（https 直链播放/拖动/续播） | 未做 | 需要真机 + 可用网关；文档 00 的门槛未在本机满足，作为已知前置条件留给首次实机验证 |
| 自检总入口 | 通过 | `verify.ps1` 步骤 0–3 全通过，退出码 0 |

## 机械检查

```
score-kotlin.ps1 输出摘要：
TelegramFileAccess.kt    113 行  嵌套 3  最长 encode(15)              通过
TelegramGateway.kt        61 行  嵌套 3  最长 children(39)            通过
TelegramGatewayClient.kt 188 行  嵌套 3  最长 toEntry(19)             通过
TelegramMountAccess.kt    49 行  嵌套 1  最长 list(28)                通过
TelegramMountEntry.kt    234 行  嵌套 5  最长 TelegramFormFields(45)  通过
否决项：无（无 TODO/FIXME、无 println、无 !!、无空 catch、文件头齐全、注释为中文）
```

## 六维评分

| 维度 | 权重 | 评分 | 得分 | 依据 |
| --- | --- | --- | --- | --- |
| 1 职责边界 | 2 | 1.00 | 2.00 | 五文件各自单一职责：契约（Gateway）/HTTP 实现/挂载转换/路由分发/对话框；目录语义与传输分离，测试可用 FakeGateway 顶替 |
| 2 结构与扁平 | 2 | 0.75 | 1.50 | 主流程均为线性；`TelegramMountEntry.kt` 中两个对话框 + 表单分成 4 个函数，但 Compose 修饰嵌套到 5 层，`rememberForkMountEntry` 内仍有 3 个回调分支 |
| 3 中文注释 | 2 | 0.90 | 1.80 | 每个公开类型/函数都有 `/** */` 说明职责与边界；`fork:` 前缀便于上游 diff 时辨认；转义规则在 `TelegramPath` 处写清了"为什么" |
| 4 可读性 | 2 | 0.85 | 1.70 | 名字表达意图（`TelegramPath.encode/decode`、`channelIdOf`）；错误信息面向用户；`json` 与 DTO 集中在文件尾部，不与流程混杂 |
| 5 健壮性 | 1 | 0.75 | 0.75 | 明确透传 `CancellationException`、`ignoreUnknownKeys` 兼容网关加字段、HTTP 超时 15s/10s；不足：429 未做退避（文档约定"不自动重试"）、`token` 为空时 `contentUrl` 仍拼 `?token=` |
| 6 上游亲和度 | 1 | 0.90 | 0.90 | 上游动 3 处换行级接线（共 18 行增量：14+6+4 预算内），无共享模块改动；`MpvPlaybackBackend` 未改（`localUri` 本就把非 `content:` 原样返回） |
| **合计** | **10** | — | **8.65** | |

## 自检发现并修复的缺陷

1. **播放链路会掉进云端分支**：Telegram 挂载的 `playbackPath` 返回 http(s) 直链，但 Android 播放器
   `MediampVideoPlayerScreen.resolveLocalPath` 用 `isAndroidLocalPathPresent` 过滤，URL 被判为“本地方案不存在”
   → 回退到 PikPak 云端 `preparePlayback`，而 Telegram 文件没有云盘 id，必然失败。
   修复：在该判定处放行 `TelegramStreamUrl.isStreamUrl`（白名单 +1/−1），`MpvPlaybackBackend.localUri`
   本身对非 `content:` 原样返回，mpv 可直接打开网关直链；补充单测覆盖直链/本机路径/content URI/null 四种输入。
2. **`verify.ps1` 在 PATH 缺 git 时连环报错**：`$Root` 由 `git` 输出赋值，git 缺失时在 `Set-StrictMode` 下抛“变量未设置”，
   真实原因被掩盖。修复：先 `Get-Command git` 给出可读提示并退出 1，读取 git 输出时加 `Select-Object -First 1` 防空。
3. **`verify.ps1` 保存为无 BOM UTF-8**：Windows PowerShell 5.1 按 ANSI 解码中文注释 → 解析失败。已恢复 UTF-8 BOM。
4. **频道留空点击“连接并挂载”无反馈**：原实现发现 `channel.isBlank()` 直接 return，对话框既不报错也不关闭，
   用户会误以为点击失效。修复：留空时在对话框内显示“请填写频道”，不再静默返回。

## 结论

通过（≥ 8）。

已知限制（写入文档 06 第 6 节，非阻塞）：

- `LocalLocation` 禁止段内出现 `:` `/`，含这些字符的文件名在 id 中以 `%3A`、`%2F` 存储；展示名仍是原名，只有上层面包屑会显示转义形式。
- 每次列目录都会请求当前节点，缓存只省父级的逐段解析。
- 429/5xx 只展示错误，不自动重试，播放地址为网关直链（播放器自行协商 Range/跳转）。

改进建议（非阻塞，下次触碰时做）：

- `TelegramMountEntry.kt` 可把表单字段抽成独立 Composable，进一步压嵌套到 4 层。
- `contentUrl` 在 `token` 为空时省略查询串，避免 `?token=` 噪音。
