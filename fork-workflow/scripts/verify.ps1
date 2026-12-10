<#
.SYNOPSIS
    Fork 提交前一键自检：边界、机械评分、上游冲突预演，可选双端编译。

.DESCRIPTION
    依次执行 5 步，全部通过才退出 0：
      1. check-diff     上游文件是否在白名单与预算内、有无冲突标记
      2. scan-secrets    改动里是否有本机路径、真实邮箱、密钥
      3. score-kotlin   Fork 新增 Kotlin 代码的硬指标
      4. sync-upstream  上游同步冲突预演（只读）
      5. 编译（-Compile）:desktopApp 与 :app 双端编译

    任一步失败即停止后续步骤并退出 1，避免在必坏的基础上继续验证。

.PARAMETER Compile
    追加双端编译。首次运行会下载 Gradle 依赖，耗时较长。

.PARAMETER SkipSync
    跳过上游冲突预演（离线或未配置 remote 时使用）。

.EXAMPLE
    pwsh -File fork-workflow/scripts/verify.ps1
    pwsh -File fork-workflow/scripts/verify.ps1 -Compile
#>
[CmdletBinding()]
param(
    [switch]$Compile,
    [switch]$SkipSync,
    [string]$Base
)

$ErrorActionPreference = 'Continue'  # git 等外部命令的进度/提示写 stderr，Stop 会误判为异常；失败一律按退出码显式判定
Set-StrictMode -Version Latest

# 先确认 git 可用：脚本后面全靠它定位仓库根，缺 git 时直接给出可读提示，避免变量未定义导致的连环报错。
$git = (Get-Command git -ErrorAction SilentlyContinue).Source
if (-not $git) {
    Write-Host '未找到 git，请把 Git 的 cmd 目录加入 PATH 后重试。' -ForegroundColor Red
    exit 1
}

$Root = (& $git -C $PSScriptRoot rev-parse --show-toplevel | Select-Object -First 1)
if (-not $Root) {
    Write-Host 'git rev-parse 未能定位仓库根目录，请确认脚本位于仓库内。' -ForegroundColor Red
    exit 1
}
$Root = $Root.Trim()
$Scripts = Join-Path $Root 'fork-workflow/scripts'

# 子脚本用当前宿主执行（Windows PowerShell 5.1 与 PowerShell 7 均可），避免依赖 pwsh
$HostExe = (Get-Process -Id $PID).Path
if (-not $HostExe) { $HostExe = 'powershell.exe' }

function Invoke-Step {
    param([string]$Name, [scriptblock]$Action)
    Write-Host "`n=== $Name ===" -ForegroundColor Cyan
    # 用 Out-Host 展示子进程输出，避免把输出当成函数返回值
    & $Action | Out-Host
    $code = $LASTEXITCODE
    if ($null -eq $code) { $code = 0 }
    return [pscustomobject]@{ 步骤 = $Name; 结果 = if ($code -eq 0) { '通过' } else { "失败($code)" }; Code = $code }
}

$results = @()

$results += Invoke-Step -Name '0. 环境检查' -Action {
    Write-Host "仓库：$Root"
    Write-Host "分支：$((& $git -C $Root rev-parse --abbrev-ref HEAD | Select-Object -First 1).Trim())"
    Write-Host "HEAD：$((& $git -C $Root rev-parse --short HEAD | Select-Object -First 1).Trim())"
    $remotes = @(& $git -C $Root remote)
    Write-Host "remote：$($remotes -join ', ')"
    if ($remotes -notcontains 'upstream') {
        Write-Host '未配置 upstream remote，可用 sync-upstream.ps1 自动添加。' -ForegroundColor Yellow
    }
    $global:LASTEXITCODE = 0
}

$results += Invoke-Step -Name '1. 改动边界（check-diff）' -Action {
    $common = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $Scripts 'check-diff.ps1'))
    if ($Base) { & $HostExe @common -Base $Base } else { & $HostExe @common }
}

$results += Invoke-Step -Name '2. 脱敏扫描（scan-secrets）' -Action {
    & $HostExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Scripts 'scan-secrets.ps1')
}

$results += Invoke-Step -Name '3. Kotlin 机械评分（score-kotlin）' -Action {
    & $HostExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Scripts 'score-kotlin.ps1')
}

if (-not $SkipSync) {
    $results += Invoke-Step -Name '4. 上游冲突预演（sync-upstream -Rehearse）' -Action {
        & $HostExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $Scripts 'sync-upstream.ps1') -Rehearse
    }
}

if ($Compile) {
    $gradlew = Join-Path $Root 'gradlew.bat'
    $results += Invoke-Step -Name '5a. 桌面端编译' -Action {
        & $gradlew -q :shared:compileKotlinDesktop :ui-drive:compileKotlinDesktop :desktopApp:compileKotlinDesktop 2>&1 | Select-Object -Last 20
    }
    $results += Invoke-Step -Name '5b. Android 编译' -Action {
        & $gradlew -q -Ppiko.enableAndroid=true :app:compileDebugKotlin 2>&1 | Select-Object -Last 20
    }
}

Write-Host "`n=== 汇总 ===" -ForegroundColor Cyan
$results | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

$failedSteps = @($results | Where-Object { $_.Code -ne 0 })
if ($failedSteps.Count -gt 0) {
    Write-Host '自检未通过：' -ForegroundColor Red
    $failedSteps | ForEach-Object { Write-Host "  $($_.步骤) → $($_.结果)" -ForegroundColor Red }
    exit 1
}

Write-Host '自检全部通过。评分记录见 fork-workflow/reviews/，合并前确认总分 ≥ 8。' -ForegroundColor Green
exit 0
