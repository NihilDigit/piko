# fork-workflow：Android 端最小改动开发流程

本目录只放**流程、规范与工具**，不含业务代码。业务代码的新增部分统一落在
`dev/piko/fork/` 命名空间（见 `02-最小改动约束.md`），因此本目录与业务代码彼此独立，
上游（`NihilDigit/piko`）也永远不会修改这里。

## 为什么需要它

这个仓库是 `NihilDigit/piko` 的个人 Fork，目标只有一个：在 Android 端增加
「Telegram 频道虚拟挂载」。上游仍在高频提交（主分支近期以发布与 CI 为主），
如果改动散落进上游文件，每次同步都会产生冲突，最终无法维护。

本流程的核心不是"少写代码"，而是**让改动可被机械地验证为"小"**：
新增代码进独立命名空间，上游文件只留接线，冲突面固定为 3 个已知文件的一小段。

## 五条铁律

1. **`main` 只做上游镜像**：不回放、不提交本地功能；本地工作永远在 `fork/android` 及其分支上。
2. **新逻辑只进 `dev/piko/fork/`**：同一功能不允许一半在新文件、一半改上游实现。
3. **上游文件只做接线**：每个被改的上游文件都必须在 `allowlist.txt` 里，且行数不超过上限。
4. **每段代码过 10 分制**：低于 8 分不合并，不写"以后再优化"。
5. **同步上游必须先预演**：`sync-upstream.ps1 -Rehearse` 通过后才允许真正合并。

## 目录

| 文件 | 内容 |
| --- | --- |
| `01-上游同步与分支模型.md` | 仓库角色、分支职责、同步与冲突处理 |
| `02-最小改动约束.md` | 改动预算、文件白名单、扩展缝（含本项目实测接口） |
| `03-编码规范与中文注释.md` | Kotlin 结构、中文注释、日志与错误处理约定 |
| `04-评分卡与合并门禁.md` | 10 分制评分卡、硬否决项、评审记录流程 |
| `05-自检与冲突处理.md` | 提交前自检、编译验证、冲突处置与回滚 |
| `06-telegram-gateway-contract.md` | Android 端 Telegram 挂载与网关之间的最小接口契约 |
| `allowlist.txt` | 允许改动的上游文件及行数上限（唯一权威） |
| `scripts/check-diff.ps1` | 改动守卫：白名单、预算、冲突标记、命名空间 |
| `scripts/score-kotlin.ps1` | 机械评分：嵌套、函数长度、中文注释、硬否决 |
| `scripts/scan-secrets.ps1` | 脱敏扫描：本机路径、真实邮箱、密钥字面量、内网地址 |
| `scripts/sync-upstream.ps1` | 上游同步：抓取、差异报告、冲突预演（不自动解决冲突） |
| `scripts/verify.ps1` | 一键自检：守卫 + 脱敏 + 评分 + 冲突预演（可选双端编译） |
| `tests/run-tests.ps1` | 工具自测：10 个用例覆盖预算、命名空间、冲突、评分、预演 |
| `tests/fixtures/` | 好/坏 Kotlin 夹具，供 score-kotlin 自测 |
| `templates/review-record.md` | 每段代码的评分记录模板 |
| `reviews/` | 评分记录归档（`NNNN-范围.md`） |

## 快速开始

脚本在 Windows PowerShell 5.1 与 PowerShell 7 下均可运行；已装 PS7 时把
`powershell` 换成 `pwsh` 亦可，参数完全一致。

```powershell
# 首次：注册 upstream 并预演冲突（只读远程，不改工作区）
powershell -NoProfile -File fork-workflow/scripts/sync-upstream.ps1 -Rehearse

# 每次提交前：守卫 + 机械评分 + 冲突预演
powershell -NoProfile -File fork-workflow/scripts/verify.ps1

# 带双端编译的完整自检（首次会下载 Gradle 依赖）
powershell -NoProfile -File fork-workflow/scripts/verify.ps1 -Compile

# 工具自身的回归测试（在仓库内建临时仓库，自清理）
powershell -NoProfile -File fork-workflow/tests/run-tests.ps1
```

## 与仓库既有约定的关系

仓库根 `AGENTS.md` 与各子目录 `AGENTS.md` 记录的是**上游工程约定**（模块职责、
构建命令、双端编译要求），优先级高于本文档。本目录只补充 Fork 特有的三条：
命名空间隔离、上游文件白名单、10 分制门禁。两者冲突时以 `AGENTS.md` 为准，
并在本目录同步修订。
