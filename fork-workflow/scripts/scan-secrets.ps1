<#
.SYNOPSIS
    脱敏扫描：确认本次改动没有把本机路径、真实邮箱、密钥或私有地址带进公开仓库。

.DESCRIPTION
    只扫描「当前分支相对基线（默认 upstream/main）的改动文件」以及工作区未提交的改动，
    避免对上游既有代码产生噪音。逐行匹配以下高危模式，命中即退出 1：

      1. Windows 本机路径：C:\Users\...、D:\Documents\...、D:\Code1Project\...
      2. 真实邮箱：排除 GitHub 的 noreply 地址与 example.com 占位
      3. 密钥字面量：token / secret / password / api_key / api_hash / session 赋值
      4. 已知密钥前缀：ghp_、github_pat_、AKIA、sk-...
      5. 私钥文件头：-----BEGIN ... PRIVATE KEY-----
      6. 内网地址：10.x / 172.16-31.x / 192.168.x

    占位符（<...>、your-、example.com、*.test、gateway_token 这类键名）不计为违规，
    否则示例代码与文档模板会天天误报。

.PARAMETER Base
    对比基线，默认 upstream/main；仓库没有 upstream 时用 origin/main。

.PARAMETER Allow
    额外放行的正则（文件内容匹配到即跳过），用于确实需要展示的样例。
#>
[CmdletBinding()]
param(
    [string]$Base,
    [string[]]$Allow = @()
)

$ErrorActionPreference = 'Continue'  # git 的提示写 stderr，失败一律按退出码判定
Set-StrictMode -Version Latest

# 扫描范围只有文本文件；二进制或自动生成的产物不参与匹配。
$TextExtensions = @('.kt', '.kts', '.md', '.ps1', '.psm1', '.txt', '.yml', '.yaml', '.json', '.toml', '.properties')
# 每类模式都带一句中文说明，命中后直接告诉作者哪里出了问题。
$Rules = @(
    @{ Name = '本机用户路径'; Pattern = '[A-Za-z]:\\(Users|Documents|Desktop|Downloads|AppData|Program Files|Code[^\\\s]*)' },
    @{ Name = '真实邮箱'; Pattern = '\b[\w.+-]+@(?!users\.noreply\.github\.com\b)[\w-]+(\.[\w-]+)+\b' },
    @{ Name = '密钥字面量'; Pattern = '(?i)\b(token|secret|password|api[_-]?key|api_hash|session)\b\s*[:=]\s*["''][^"'']{16,}["'']' },
    @{ Name = '已知密钥前缀'; Pattern = '\b(ghp_|gho_|github_pat_|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,})' },
    @{ Name = '私钥文件头'; Pattern = '-----BEGIN [A-Z ]*PRIVATE KEY-----' },
    @{ Name = '内网地址'; Pattern = '\b(10\.\d{1,3}|172\.(1[6-9]|2\d|3[01])|192\.168)\.\d{1,3}\.\d{1,3}\b' }
)
# 明显是示例/文档模板的值直接放过，避免正常改动被拦下。
$AllowedValue = '(?i)(<[^>]*>|your[-_]|example\.|\.test\b|gateway_token|localhost|127\.0\.0\.1|0\.0\.0\.0|xxx)'

function Get-ChangedFiles {
    param([string]$Root, [string]$Baseline)
    $names = @()
    if ($Baseline) {
        $names += @(& git -C $Root -c core.quotepath=false diff --name-only "$Baseline...HEAD" 2>$null)
    }
    # 未提交的改动也要扫，否则「先自检再提交」会漏掉正在写的敏感内容。
    $status = @(& git -C $Root -c core.quotepath=false status --porcelain 2>$null)
    foreach ($line in $status) {
        if ($line.Length -gt 3) { $names += $line.Substring(3).Trim().Trim('"') }
    }
    return @($names | Where-Object { $_ } | Sort-Object -Unique)
}

function Test-AllowedLine {
    param([string]$Line, [string[]]$AllowPatterns)
    foreach ($pattern in $AllowPatterns) {
        if ($Line -match $pattern) { return $true }
    }
    if ($Line -match $AllowedValue) { return $true }
    return $false
}

$root = (git -C $PSScriptRoot rev-parse --show-toplevel 2>$null | Select-Object -First 1)
if (-not $root) {
    Write-Host '未找到仓库根目录，请在仓库内运行。' -ForegroundColor Red
    exit 1
}
$root = $root.Trim()

$baseline = $Base
if (-not $baseline) {
    $remotes = @(git -C $root remote 2>$null)
    $baseline = if ($remotes -contains 'upstream') { 'upstream/main' } else { 'origin/main' }
}
git -C $root rev-parse --verify --quiet $baseline > $null
if ($LASTEXITCODE -ne 0) {
    Write-Host "基线 $baseline 不存在，可用 -Base 指定，例如 -Base origin/main。" -ForegroundColor Red
    exit 1
}

$files = Get-ChangedFiles -Root $root -Baseline $baseline
$targets = @($files | Where-Object {
    $TextExtensions -contains [IO.Path]::GetExtension($_).ToLowerInvariant()
})

if ($targets.Count -eq 0) {
    Write-Host "基线 $baseline 以来没有需要扫描的文本改动。" -ForegroundColor Green
    exit 0
}

$violations = @()
# 本脚本自己要写出全部危险模式，属于「规则的载体」，跳过自身以免自我误报。
$selfFile = 'fork-workflow/scripts/scan-secrets.ps1'
foreach ($file in $targets) {
    if ($file -eq $selfFile) { continue }
    $path = Join-Path $root $file
    if (-not (Test-Path -LiteralPath $path)) { continue }
    $lines = [IO.File]::ReadAllLines($path, [Text.Encoding]::UTF8)
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        foreach ($rule in $Rules) {
            if ($line -notmatch $rule.Pattern) { continue }
            if (Test-AllowedLine -Line $line -AllowPatterns $Allow) { continue }
            $violations += [pscustomobject]@{
                文件 = $file
                行号 = $i + 1
                类型 = $rule.Name
                内容 = $line.Trim()
            }
        }
    }
}

if ($violations.Count -eq 0) {
    Write-Host "扫描 $($targets.Count) 个改动文件，未发现敏感信息。" -ForegroundColor Green
    exit 0
}

Write-Host "发现 $($violations.Count) 处疑似敏感信息：" -ForegroundColor Red
$violations | Format-Table -AutoSize -Wrap | Out-String -Width 200 | Write-Host
Write-Host '处理方式：本机路径换成相对路径或占位符；密钥改为从设置/环境变量读取；示例值加 example/your- 前缀。' -ForegroundColor Yellow
exit 1
