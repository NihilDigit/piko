<#
.SYNOPSIS
    检查当前改动是否越过 Fork 的最小改动边界。

.DESCRIPTION
    三类检查，任一失败即退出码 1：
      1. 上游文件改动必须在 allowlist.txt 内且不超过行数预算；
      2. Fork 自己的代码必须位于 dev/piko/fork/ 命名空间或 fork-workflow/ 目录；
      3. 改动文件中不得残留冲突标记。

    只读，不修改工作区。

.PARAMETER Base
    比较基准，默认 upstream/main；不存在时回退 origin/main。

.PARAMETER Allowlist
    白名单文件路径，默认仓库内 fork-workflow/allowlist.txt。

.PARAMETER RepoRoot
    目标仓库，默认脚本所属仓库；自测时指向临时仓库。

.PARAMETER StagedOnly
    只看暂存区（git diff --cached），默认比较工作区与基准。

.EXAMPLE
    powershell -NoProfile -File fork-workflow/scripts/check-diff.ps1
#>
[CmdletBinding()]
param(
    [string]$Base,
    [string]$Allowlist,
    [string]$RepoRoot,
    [switch]$StagedOnly
)

$ErrorActionPreference = 'Continue'  # git 等外部命令的进度/提示写 stderr，Stop 会误判为异常；失败一律按退出码显式判定
Set-StrictMode -Version Latest

# 仓库根目录：脚本固定位于 <root>/fork-workflow/scripts/；-RepoRoot 用于对其它仓库做自测
$Root = if ($RepoRoot) {
    (Resolve-Path -LiteralPath $RepoRoot).Path
} else {
    (& git -C $PSScriptRoot rev-parse --show-toplevel).Trim()
}
if (-not $Root) { throw '当前目录不是 git 仓库' }

if (-not $Allowlist) { $Allowlist = Join-Path $Root 'fork-workflow/allowlist.txt' }

function Resolve-BaseRef {
    param([string]$Candidate, [string]$RepoRoot)
    $refs = @($Candidate, 'upstream/main', 'origin/main') | Where-Object { $_ }
    foreach ($ref in $refs) {
        & git -C $RepoRoot rev-parse --verify --quiet "$ref^{commit}" 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) { return $ref }
    }
    return $null
}

function Read-Allowlist {
    param([string]$Path)
    $table = @{}
    if (-not (Test-Path -LiteralPath $Path)) { return $table }
    $index = 0
    foreach ($line in Get-Content -LiteralPath $Path -Encoding utf8) {
        $index++
        $text = $line.Trim()
        if ($text -eq '' -or $text.StartsWith('#')) { continue }
        $parts = $text.Split('|')
        if ($parts.Count -lt 3) {
            Write-Host "白名单第 $index 行格式错误，应为 <路径>|<行数>|<理由>" -ForegroundColor Yellow
            continue
        }
        $file = $parts[0].Trim().Replace('\', '/')
        $budget = 0
        if (-not [int]::TryParse($parts[1].Trim(), [ref]$budget)) {
            Write-Host "白名单第 $index 行行数不是整数：$($parts[1])" -ForegroundColor Yellow
            continue
        }
        $table[$file] = @{ Budget = $budget; Reason = $parts[2].Trim(); Line = $index }
    }
    return $table
}

function ConvertFrom-GitZ {
    param([object[]]$Raw)
    $items = @()
    foreach ($chunk in $Raw) {
        foreach ($part in ([string]$chunk).Split([char]0)) {
            $path = $part.Trim()
            if ($path) { $items += $path.Replace('\', '/') }
        }
    }
    return $items
}

function Get-ChangedFiles {
    param([string]$RepoRoot, [string]$BaseRef, [switch]$Staged)

    $gitArgs = if ($Staged) { @('diff', '--cached', '--name-only', '--no-renames', '-z', $BaseRef) }
               else { @('diff', '--name-only', '--no-renames', '-z', $BaseRef) }

    $raw = & git -C $RepoRoot @gitArgs 2>&1
    if ($LASTEXITCODE -ne 0) { throw "git diff 失败：基准 $BaseRef" }

    $files = @(ConvertFrom-GitZ -Raw $raw)
    if (-not $Staged) {
        $others = & git -C $RepoRoot ls-files --others --exclude-standard -z 2>&1
        if ($LASTEXITCODE -eq 0) { $files += @(ConvertFrom-GitZ -Raw $others) }
    }
    return @($files | Sort-Object -Unique)
}

function Get-LineDelta {
    param([string]$RepoRoot, [string]$Path, [string]$BaseRef, [switch]$Staged)
    $gitArgs = if ($Staged) { @('diff', '--cached', '--numstat', '--no-renames', $BaseRef, '--', $Path) }
               else { @('diff', '--numstat', '--no-renames', $BaseRef, '--', $Path) }
    $raw = & git -C $RepoRoot @gitArgs 2>&1
    if ($LASTEXITCODE -ne 0) { return 0 }
    $delta = 0
    foreach ($line in $raw) {
        if (-not ([string]$line).Trim()) { continue }
        $cols = ([string]$line).Split("`t")
        if ($cols.Count -lt 3) { continue }
        foreach ($value in @($cols[0], $cols[1])) {
            $number = 0
            if ([int]::TryParse($value, [ref]$number)) { $delta += $number }
        }
    }
    return $delta
}

function Get-FileLineCount {
    param([string]$RepoRoot, [string]$Path)
    $full = Join-Path $RepoRoot $Path
    if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { return 0 }
    $lines = @(Get-Content -LiteralPath $full -Encoding utf8 -ErrorAction SilentlyContinue)
    return $lines.Count
}

function Get-ConflictLines {
    param([string]$RepoRoot, [string]$Path)
    $full = Join-Path $RepoRoot $Path
    if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { return @() }
    $hits = @()
    $no = 0
    foreach ($line in Get-Content -LiteralPath $full -Encoding utf8) {
        $no++
        if ($line -match '^(<{7}|={7}|>{7})( |$)') { $hits += $no }
    }
    return @($hits)
}

function Test-ForkPath {
    param([string]$Path)
    if ($Path -like 'fork-workflow/*') { return $true }
    if ($Path -like '*/dev/piko/fork/*') { return $true }
    return $false
}

$baseRef = if ($Base) { Resolve-BaseRef -Candidate $Base -RepoRoot $Root } else { Resolve-BaseRef -Candidate $null -RepoRoot $Root }
if (-not $baseRef) {
    Write-Host '找不到可用基准：先执行 `git fetch upstream` 或指定 -Base <ref>' -ForegroundColor Red
    exit 2
}

$allow = Read-Allowlist -Path $Allowlist
$changed = @(Get-ChangedFiles -RepoRoot $Root -BaseRef $baseRef -Staged:$StagedOnly)
$untracked = @()
if (-not $StagedOnly) {
    $untracked = @(ConvertFrom-GitZ -Raw (& git -C $Root ls-files --others --exclude-standard -z 2>&1))
}

if ($changed.Count -eq 0) {
    Write-Host "基准 $baseRef 之后没有任何改动。" -ForegroundColor Green
    exit 0
}

$violations = @()
$conflicts = @()
$rows = @()

foreach ($file in $changed) {
    $delta = Get-LineDelta -RepoRoot $Root -Path $file -BaseRef $baseRef -Staged:$StagedOnly
    if ($untracked -contains $file) { $delta = Get-FileLineCount -RepoRoot $Root -Path $file }

    $markers = @(Get-ConflictLines -RepoRoot $Root -Path $file)
    if ($markers.Count -gt 0) {
        $conflicts += "$file（第 $($markers -join ', ') 行）"
    }

    if (Test-ForkPath -Path $file) {
        $rows += [pscustomobject]@{ 文件 = $file; 行数 = $delta; 归属 = 'Fork 自有'; 预算 = '—'; 结论 = '通过' }
        continue
    }

    if (-not $allow.ContainsKey($file)) {
        $violations += "$file：不在白名单内（$delta 行）"
        $rows += [pscustomobject]@{ 文件 = $file; 行数 = $delta; 归属 = '上游'; 预算 = '未登记'; 结论 = '越界' }
        continue
    }

    $budget = $allow[$file].Budget
    if ($delta -gt $budget) {
        $violations += "$file：改动 $delta 行，超过预算 $budget 行"
        $rows += [pscustomobject]@{ 文件 = $file; 行数 = $delta; 归属 = '上游'; 预算 = $budget; 结论 = '超预算' }
    } else {
        $rows += [pscustomobject]@{ 文件 = $file; 行数 = $delta; 归属 = '上游'; 预算 = $budget; 结论 = '通过' }
    }
}

Write-Host "基准：$baseRef" -ForegroundColor Cyan
$rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

if ($conflicts.Count -gt 0) {
    Write-Host '发现冲突标记：' -ForegroundColor Red
    $conflicts | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
}
if ($violations.Count -gt 0) {
    Write-Host '越界改动：' -ForegroundColor Red
    $violations | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
}

if ($conflicts.Count -gt 0 -or $violations.Count -gt 0) {
    Write-Host "`ncheck-diff 失败：$($violations.Count) 处越界，$($conflicts.Count) 处冲突标记。" -ForegroundColor Red
    exit 1
}

Write-Host "`ncheck-diff 通过：$($changed.Count) 个文件改动均在边界内。" -ForegroundColor Green
exit 0
