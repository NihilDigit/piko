<#
.SYNOPSIS
    同步上游：预演冲突（默认只读）或在确认后执行 rebase。

.DESCRIPTION
    默认行为（不传 -Apply）：
      1. 确保 upstream remote 存在并 fetch；
      2. 报告本地与上游的提交差、改动文件数；
      3. -Rehearse 时用 git merge-tree 在临时对象库里试合并，只输出冲突文件。

    传 -Apply 才改动工作区：先把 main 快进到上游，再把当前分支 rebase 到上游。

.PARAMETER Rehearse
    只预演冲突，不改工作区。推荐每次同步前先跑一次。

.PARAMETER Apply
    真正执行：main 快进 + 当前分支 rebase。要求工作区干净。

.PARAMETER Remote
    上游 remote 名，默认 upstream。

.PARAMETER Branch
    上游分支，默认 main。

.EXAMPLE
    pwsh -File fork-workflow/scripts/sync-upstream.ps1 -Rehearse
#>
[CmdletBinding()]
param(
    [switch]$Rehearse,
    [switch]$Apply,
    [string]$Remote = 'upstream',
    [string]$Branch = 'main',
    [string]$RepoRoot,
    [switch]$NoFetch,
    [switch]$AllowDirty
)

$ErrorActionPreference = 'Continue'  # git 等外部命令的进度/提示写 stderr，Stop 会误判为异常；失败一律按退出码显式判定
Set-StrictMode -Version Latest

$Root = if ($RepoRoot) {
    (Resolve-Path -LiteralPath $RepoRoot).Path
} else {
    (& git -C $PSScriptRoot rev-parse --show-toplevel).Trim()
}
$UpstreamUrl = 'https://github.com/NihilDigit/piko.git'

function Invoke-Git {
    param([string[]]$GitArgs, [switch]$Quiet)
    $output = & git -C $Root @GitArgs 2>&1
    $code = $LASTEXITCODE
    if (-not $Quiet -and $output) { $output | ForEach-Object { Write-Host "  $_" } }
    return @{ Output = @($output); Code = $code }
}

if (-not $Apply -and -not $Rehearse) { $Rehearse = $true }

# 1. remote 就绪
$remotes = @(& git -C $Root remote)
if ($remotes -notcontains $Remote) {
    Write-Host "未配置 $Remote，正在添加 $UpstreamUrl" -ForegroundColor Yellow
    Invoke-Git -GitArgs @('remote', 'add', $Remote, $UpstreamUrl) | Out-Null
    # 保险：禁止向上游推送
    & git -C $Root remote set-url --push $Remote 'DISABLED' 2>$null | Out-Null
}

if (-not $NoFetch) {
    Write-Host "拉取 $Remote ..." -ForegroundColor Cyan
    $fetch = Invoke-Git -GitArgs @('fetch', $Remote, '--prune') -Quiet
    if ($fetch.Code -ne 0) {
        Write-Host "拉取失败，检查网络或 remote 配置：$($fetch.Output -join ' ')" -ForegroundColor Red
        exit 2
    }
}

$target = "$Remote/$Branch"
& git -C $Root rev-parse --verify --quiet "$target^{commit}" | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Host "找不到 $target，确认上游分支名是否正确。" -ForegroundColor Red
    exit 2
}

$head = (& git -C $Root rev-parse --abbrev-ref HEAD).Trim()
Write-Host "当前分支：$head    上游：$target ($((& git -C $Root rev-parse --short $target).Trim()))" -ForegroundColor Cyan

# 2. 差异统计
$counts = (& git -C $Root rev-list --left-right --count "$head...$target").Trim().Split("`t")
$localAhead = [int]$counts[0]
$upstreamAhead = [int]$counts[1]

Write-Host "本地领先 $localAhead 个提交，上游领先 $upstreamAhead 个提交。"

if ($upstreamAhead -eq 0) {
    Write-Host '上游没有新提交，无需同步。' -ForegroundColor Green
    exit 0
}

$stat = @(& git -C $Root diff --stat "$head...$target" | Select-Object -Last 1)
Write-Host "上游改动：$($stat -join '')"
$upstreamFiles = @(& git -C $Root diff --name-only "$head...$target")
$touchedAllowlist = @($upstreamFiles | Where-Object { $_ -like 'fork-workflow/*' -or $_ -like '*/dev/piko/fork/*' })
if ($touchedAllowlist.Count -gt 0) {
    Write-Host '注意：上游改动了 Fork 命名空间或流程目录，需人工确认（正常不应发生）。' -ForegroundColor Yellow
    $touchedAllowlist | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
}

# 3. 冲突预演
if ($Rehearse) {
    Write-Host "`n冲突预演（merge-tree，不改工作区）..." -ForegroundColor Cyan
    $tree = & git -C $Root merge-tree --write-tree --name-only $head $target 2>&1
    $code = $LASTEXITCODE
    $text = @($tree)

    if ($code -eq 0) {
        Write-Host '结论：no conflicts，可安全 rebase。' -ForegroundColor Green
        exit 0
    }

    $conflicted = @($text | Where-Object { $_ -and $_ -notmatch '^\d+$' -and $_ -notmatch '^(Auto-merging|CONFLICT|Merge|changed in both|base|our|their)' -and $_ -notmatch '\s' })
    Write-Host '结论：存在冲突，禁止直接 rebase。' -ForegroundColor Red
    if ($conflicted.Count -gt 0) {
        Write-Host '冲突文件：' -ForegroundColor Red
        $conflicted | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    } else {
        Write-Host ($text -join "`n") -ForegroundColor Red
    }
    exit 1
}

# 4. 真正应用
if (-not $AllowDirty) {
    $dirty = (& git -C $Root status --porcelain)
    if ($dirty) {
        Write-Host '工作区不干净，先提交或 stash；确需继续请加 -AllowDirty。' -ForegroundColor Red
        exit 2
    }
}

Write-Host "`n开始同步：main 快进 → 当前分支 rebase" -ForegroundColor Cyan
$mainRef = & git -C $Root rev-parse --verify --quiet "refs/heads/$Branch"
if ($LASTEXITCODE -eq 0) {
    $result = Invoke-Git -GitArgs @('fetch', '.', "$($target):$Branch")
    if ($result.Code -ne 0) { $result = Invoke-Git -GitArgs @('branch', '-f', $Branch, $target) }
} else {
    Invoke-Git -GitArgs @('branch', $Branch, $target) | Out-Null
}

if ($head -ne $Branch) {
    $rebase = Invoke-Git -GitArgs @('rebase', $target)
    if ($rebase.Code -ne 0) {
        Write-Host "rebase 出现冲突，已停在冲突点。解决后执行 git rebase --continue，放弃执行 git rebase --abort。" -ForegroundColor Red
        exit 1
    }
}

Write-Host '同步完成。若分支已推送，用：git push --force-with-lease origin ' -NoNewline -ForegroundColor Green
Write-Host $head -ForegroundColor Green
exit 0
