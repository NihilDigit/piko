<#
.SYNOPSIS
    对 fork-workflow 的守卫脚本做自测：在临时仓库里造场景，断言退出码。

.DESCRIPTION
    共 9 个用例：边界预算、命名空间、冲突标记、Kotlin 机械检查、上游冲突预演。
    不触碰真实仓库，全部在 %TEMP% 下的临时目录完成。

.PARAMETER Keep
    保留临时目录，便于排查。

.PARAMETER ShowOutput
    显示子脚本完整输出。

.EXAMPLE
    powershell -NoProfile -File fork-workflow/tests/run-tests.ps1
#>
[CmdletBinding()]
param(
    [switch]$Keep,
    [switch]$ShowOutput
)

$ErrorActionPreference = 'Continue'  # git 等外部命令的进度/提示写 stderr，Stop 会误判为异常；失败一律按退出码显式判定
Set-StrictMode -Version Latest

$Root = (& git -C $PSScriptRoot rev-parse --show-toplevel).Trim()
$Scripts = Join-Path $Root 'fork-workflow/scripts'
$HostExe = (Get-Process -Id $PID).Path
if (-not $HostExe) { $HostExe = 'powershell.exe' }

$Cases = New-Object System.Collections.Generic.List[object]
$FailCount = 0
$Sandboxes = New-Object System.Collections.Generic.List[string]
$TempRoot = Join-Path $Root 'fork-workflow/tests/.tmp'

function New-Sandbox {
    param([string]$Name)
    $dir = Join-Path $TempRoot ("{0}-{1}" -f $Name, [guid]::NewGuid().ToString('N').Substring(0, 8))
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    $Sandboxes.Add($dir)
    return $dir
}

function Invoke-GitQuiet {
    param([string]$Dir, [string[]]$GitArgs)
    $output = & git -C $Dir @GitArgs 2>&1
    if ($LASTEXITCODE -ne 0) { throw "git $($GitArgs -join ' ') 失败：$($output -join ' ')" }
    return ($output -join "`n").Trim()
}

function Initialize-Repo {
    param([string]$Dir)
    Invoke-GitQuiet -Dir $Dir -GitArgs @('init', '-q', '-b', 'main') | Out-Null
    Invoke-GitQuiet -Dir $Dir -GitArgs @('config', 'user.name', 'fork-test') | Out-Null
    Invoke-GitQuiet -Dir $Dir -GitArgs @('config', 'user.email', 'fork-test@example.com') | Out-Null
    Invoke-GitQuiet -Dir $Dir -GitArgs @('config', 'core.autocrlf', 'false') | Out-Null
}

function Write-TextFile {
    param([string]$Dir, [string]$Relative, [string]$Content)
    $full = Join-Path $Dir $Relative
    $parent = Split-Path -Parent $full
    if (-not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
    [System.IO.File]::WriteAllText($full, $Content, (New-Object System.Text.UTF8Encoding($false)))
}

function Invoke-Script {
    param([string]$Script, [string[]]$ScriptArgs)
    $command = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $Scripts $Script)) + $ScriptArgs
    $output = & $HostExe @command 2>&1
    $code = $LASTEXITCODE
    if ($ShowOutput) { Write-Host ($output -join "`n") -ForegroundColor DarkGray }
    return @{ Code = $code; Output = @($output) }
}

function Assert-Case {
    param([string]$Name, [int]$Expected, [hashtable]$Result)
    $actual = $Result.Code
    $ok = ($actual -eq $Expected)
    if (-not $ok) { $FailCount++ }
    $Cases.Add([pscustomobject]@{
        用例 = $Name
        期望 = $Expected
        实际 = $actual
        结果 = if ($ok) { '通过' } else { '失败' }
    })
    $color = if ($ok) { 'Green' } else { 'Red' }
    Write-Host ("[{0}] {1}（期望 {2}，实际 {3}）" -f $(if ($ok) { 'PASS' } else { 'FAIL' }), $Name, $Expected, $actual) -ForegroundColor $color
    if (-not $ok -and -not $ShowOutput) {
        $Result.Output | Select-Object -Last 12 | ForEach-Object { Write-Host "    $_" -ForegroundColor DarkYellow }
    }
}

# ---------------------------------------------------------------- 场景一：改动边界
$bounds = New-Sandbox -Name 'bounds'
Initialize-Repo -Dir $bounds

$services = "package dev.piko.ui`n`nclass PikoServices {`n    fun build(): String {`n        return `"ok`"`n    }`n}`n"
Write-TextFile -Dir $bounds -Relative 'ui-core/src/commonMain/kotlin/dev/piko/ui/PikoServices.kt' -Content $services
Write-TextFile -Dir $bounds -Relative 'shared/src/commonMain/kotlin/dev/piko/shared/data/LocalMounts.kt' -Content "package dev.piko.shared.data`n`nclass LocalMounts`n"
Write-TextFile -Dir $bounds -Relative 'fork-workflow/allowlist.txt' -Content "ui-core/src/commonMain/kotlin/dev/piko/ui/PikoServices.kt|6|测试用预算`n"
Invoke-GitQuiet -Dir $bounds -GitArgs @('add', '-A') | Out-Null
Invoke-GitQuiet -Dir $bounds -GitArgs @('commit', '-q', '-m', 'base') | Out-Null
$baseSha = Invoke-GitQuiet -Dir $bounds -GitArgs @('rev-parse', 'HEAD')

$allow = Join-Path $bounds 'fork-workflow/allowlist.txt'
$diffArgs = @('-RepoRoot', $bounds, '-Allowlist', $allow, '-Base', $baseSha)

Write-Host "`n--- 场景一：上游文件白名单与预算 ---" -ForegroundColor Cyan

# 1. 白名单内 3 行改动 → 通过
Write-TextFile -Dir $bounds -Relative 'ui-core/src/commonMain/kotlin/dev/piko/ui/PikoServices.kt' -Content ($services + "// 接线 1`n// 接线 2`n// 接线 3`n")
Assert-Case -Name '白名单内 3 行改动通过' -Expected 0 -Result (Invoke-Script -Script 'check-diff.ps1' -ScriptArgs $diffArgs)

# 2. 白名单内 9 行改动 → 超预算失败
Write-TextFile -Dir $bounds -Relative 'ui-core/src/commonMain/kotlin/dev/piko/ui/PikoServices.kt' -Content ($services + ("// 补丁`n" * 9))
Assert-Case -Name '白名单超预算被拒绝' -Expected 1 -Result (Invoke-Script -Script 'check-diff.ps1' -ScriptArgs $diffArgs)

# 3. 还原后新增 Fork 命名空间文件 → 通过
Invoke-GitQuiet -Dir $bounds -GitArgs @('checkout', '--', '.') | Out-Null
Write-TextFile -Dir $bounds -Relative 'shared/src/commonMain/kotlin/dev/piko/fork/TelegramMountAccess.kt' -Content "package dev.piko.fork.telegram`n`n/* 测试 */`nclass TelegramMountAccess`n"
Assert-Case -Name 'Fork 命名空间新增通过' -Expected 0 -Result (Invoke-Script -Script 'check-diff.ps1' -ScriptArgs $diffArgs)

# 4. 修改未登记的上游文件 → 失败
Write-TextFile -Dir $bounds -Relative 'shared/src/commonMain/kotlin/dev/piko/shared/data/LocalMounts.kt' -Content "package dev.piko.shared.data`n`nclass LocalMounts(val x: Int)`n"
Assert-Case -Name '未登记上游文件被拒绝' -Expected 1 -Result (Invoke-Script -Script 'check-diff.ps1' -ScriptArgs $diffArgs)

# 5. 冲突标记 → 失败
Write-TextFile -Dir $bounds -Relative 'shared/src/commonMain/kotlin/dev/piko/fork/Broken.kt' -Content "/* 坏文件 */`n<<<<<<< HEAD`nval a = 1`n=======`nval a = 2`n>>>>>>> upstream/main`n"
Assert-Case -Name '冲突标记被检出' -Expected 1 -Result (Invoke-Script -Script 'check-diff.ps1' -ScriptArgs $diffArgs)

# ---------------------------------------------------------------- 场景二：Kotlin 机械检查
Write-Host "`n--- 场景二：Kotlin 机械检查 ---" -ForegroundColor Cyan
Assert-Case -Name '合规样例通过' -Expected 0 -Result (Invoke-Script -Script 'score-kotlin.ps1' -ScriptArgs @('-Path', 'fork-workflow/tests/fixtures/good'))
Assert-Case -Name '反例被拒绝' -Expected 1 -Result (Invoke-Script -Script 'score-kotlin.ps1' -ScriptArgs @('-Path', 'fork-workflow/tests/fixtures/bad'))

# ---------------------------------------------------------------- 场景三：上游冲突预演
Write-Host "`n--- 场景三：上游冲突预演 ---" -ForegroundColor Cyan

$upstream = New-Sandbox -Name 'upstream'
Initialize-Repo -Dir $upstream
Write-TextFile -Dir $upstream -Relative 'README.md' -Content "base`n"
Invoke-GitQuiet -Dir $upstream -GitArgs @('add', '-A') | Out-Null
Invoke-GitQuiet -Dir $upstream -GitArgs @('commit', '-q', '-m', 'base') | Out-Null
$upstreamBase = Invoke-GitQuiet -Dir $upstream -GitArgs @('rev-parse', 'HEAD')
Write-TextFile -Dir $upstream -Relative 'README.md' -Content "upstream update`n"
Invoke-GitQuiet -Dir $upstream -GitArgs @('add', '-A') | Out-Null
Invoke-GitQuiet -Dir $upstream -GitArgs @('commit', '-q', '-m', 'upstream') | Out-Null

function New-ForkRepo {
    param([string]$Name)
    $dir = New-Sandbox -Name $Name
    Initialize-Repo -Dir $dir
    Invoke-GitQuiet -Dir $dir -GitArgs @('remote', 'add', 'upstream', $upstream) | Out-Null
    Invoke-GitQuiet -Dir $dir -GitArgs @('fetch', '-q', 'upstream') | Out-Null
    Invoke-GitQuiet -Dir $dir -GitArgs @('checkout', '-q', '-B', 'fork/android', $upstreamBase) | Out-Null
    return $dir
}

# 6. 双方改同一文件 → 预演报冲突
$conflictRepo = New-ForkRepo -Name 'conflict'
Write-TextFile -Dir $conflictRepo -Relative 'README.md' -Content "fork update`n"
Invoke-GitQuiet -Dir $conflictRepo -GitArgs @('add', '-A') | Out-Null
Invoke-GitQuiet -Dir $conflictRepo -GitArgs @('commit', '-q', '-m', 'fork') | Out-Null
Assert-Case -Name '上游冲突被识别' -Expected 1 -Result (Invoke-Script -Script 'sync-upstream.ps1' -ScriptArgs @('-Rehearse', '-RepoRoot', $conflictRepo))

# 7. 只新增文件 → 无冲突
$cleanRepo = New-ForkRepo -Name 'clean'
Write-TextFile -Dir $cleanRepo -Relative 'fork/Telegram.kt' -Content "package dev.piko.fork`n"
Invoke-GitQuiet -Dir $cleanRepo -GitArgs @('add', '-A') | Out-Null
Invoke-GitQuiet -Dir $cleanRepo -GitArgs @('commit', '-q', '-m', 'fork add') | Out-Null
Assert-Case -Name '仅新增文件无冲突' -Expected 0 -Result (Invoke-Script -Script 'sync-upstream.ps1' -ScriptArgs @('-Rehearse', '-RepoRoot', $cleanRepo))

# 8. 上游无新提交 → 直接通过
$flatRepo = New-Sandbox -Name 'flat'
Initialize-Repo -Dir $flatRepo
Invoke-GitQuiet -Dir $flatRepo -GitArgs @('remote', 'add', 'upstream', $upstream) | Out-Null
Invoke-GitQuiet -Dir $flatRepo -GitArgs @('fetch', '-q', 'upstream') | Out-Null
Invoke-GitQuiet -Dir $flatRepo -GitArgs @('checkout', '-q', '-B', 'main', 'upstream/main') | Out-Null
Assert-Case -Name '已同步时给出无需同步' -Expected 0 -Result (Invoke-Script -Script 'sync-upstream.ps1' -ScriptArgs @('-Rehearse', '-RepoRoot', $flatRepo))

# ---------------------------------------------------------------- 汇总
Write-Host "`n=== 自测汇总 ===" -ForegroundColor Cyan
$Cases | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

if (-not $Keep) {
    # 只清理本脚本创建的临时根目录：先用断言证明它在仓库内，再删除。
    # 使用 .NET API 而非 Remove-Item，避免把“递归删除”误指向仓库外路径。
    $rootPrefix = $Root.Replace('\', '/').TrimEnd('/') + '/'
    $tempPath = $TempRoot.Replace('\', '/')
    if (-not $tempPath.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "拒绝删除仓库外路径：$TempRoot"
    }
    if ([System.IO.Directory]::Exists($TempRoot)) {
        try {
            # git 对象文件在 Windows 上是只读属性，先清除再删除
            Get-ChildItem -LiteralPath $TempRoot -Recurse -Force | ForEach-Object {
                if (-not $_.PSIsContainer) { $_.IsReadOnly = $false }
            }
            [System.IO.Directory]::Delete($TempRoot, $true)
            Write-Host "已清理临时目录：$TempRoot" -ForegroundColor DarkGray
        } catch {
            Write-Host "临时目录清理失败（可手动删除）：$TempRoot" -ForegroundColor Yellow
        }
    }
} else {
    Write-Host "临时目录保留：$TempRoot" -ForegroundColor Yellow
}

if ($FailCount -gt 0) {
    Write-Host "自测失败：$FailCount 个用例未通过。" -ForegroundColor Red
    exit 1
}

Write-Host "自测全部通过：$($Cases.Count) 个用例。" -ForegroundColor Green
exit 0
