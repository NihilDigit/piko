<#
.SYNOPSIS
    对 Kotlin 新增代码做机械评分检查（嵌套、函数长度、注释、否决项）。

.DESCRIPTION
    机械检查只能下调人工评分，不能上调。检查项：
      - 硬否决：!!、GlobalScope、println、空 catch、TODO/FIXME、冲突标记、疑似密钥
      - 结构：函数嵌套 > MaxNesting、单函数 > MaxFunctionLines、单文件 > MaxFileLines
      - 注释：缺少文件头中文注释、公开函数缺少 KDoc

    任一文件不通过则退出码 1。

.PARAMETER Path
    文件或目录，可多次指定；默认扫描 Fork 命名空间。

.EXAMPLE
    pwsh -File fork-workflow/scripts/score-kotlin.ps1
#>
[CmdletBinding()]
param(
    [string[]]$Path,
    [int]$MaxNesting = 4,
    [int]$MaxFunctionLines = 60,
    [int]$MaxFileLines = 400,
    [string]$RepoRoot
)

$ErrorActionPreference = 'Continue'  # git 等外部命令的进度/提示写 stderr，Stop 会误判为异常；失败一律按退出码显式判定
Set-StrictMode -Version Latest

$Root = if ($RepoRoot) {
    (Resolve-Path -LiteralPath $RepoRoot).Path
} else {
    (& git -C $PSScriptRoot rev-parse --show-toplevel).Trim()
}
$Cjk = '[\u4e00-\u9fff]'

function Get-KotlinFiles {
    param([string[]]$Candidates, [string]$RepoRoot)
    if (-not $Candidates -or $Candidates.Count -eq 0) {
        $Candidates = @(
            (Join-Path $RepoRoot 'shared/src/commonMain/kotlin/dev/piko/fork'),
            (Join-Path $RepoRoot 'app/src/main/kotlin/dev/piko/fork')
        )
    }
    $files = @()
    foreach ($candidate in $Candidates) {
        $full = if ([System.IO.Path]::IsPathRooted($candidate)) { $candidate } else { Join-Path $RepoRoot $candidate }
        if (-not (Test-Path -LiteralPath $full)) { continue }
        if (Test-Path -LiteralPath $full -PathType Leaf) {
            if ($full -like '*.kt') { $files += (Resolve-Path -LiteralPath $full).Path }
            continue
        }
        $files += Get-ChildItem -LiteralPath $full -Recurse -Filter '*.kt' -File | ForEach-Object { $_.FullName }
    }
    return $files | Sort-Object -Unique
}

<#
    把每一行处理成“只剩代码”的形式：去掉注释与字符串字面量。
    字符串内容被替换为空，避免其中的 // 或 { } 干扰结构统计。
#>
function Get-CodeLines {
    param([string[]]$Lines)
    $result = New-Object System.Collections.Generic.List[string]
    $inBlock = $false
    $inRaw = $false
    foreach ($line in $Lines) {
        $builder = [System.Text.StringBuilder]::new()
        $inString = $false
        $index = 0
        while ($index -lt $line.Length) {
            $ch = $line[$index]
            $next = if ($index + 1 -lt $line.Length) { $line[$index + 1] } else { [char]0 }

            if ($inBlock) {
                if ($ch -eq '*' -and $next -eq '/') { $inBlock = $false; $index += 2; continue }
                $index++
                continue
            }
            if ($inRaw) {
                if ($ch -eq '"' -and $next -eq '"' -and $index + 2 -lt $line.Length -and $line[$index + 2] -eq '"') {
                    $inRaw = $false; $index += 3; continue
                }
                $index++
                continue
            }
            if ($inString) {
                if ($ch -eq '\') { $index += 2; continue }
                if ($ch -eq '"') { $inString = $false }
                $index++
                continue
            }
            if ($ch -eq '/' -and $next -eq '/') { break }
            if ($ch -eq '/' -and $next -eq '*') { $inBlock = $true; $index += 2; continue }
            if ($ch -eq '"' -and $next -eq '"' -and $index + 2 -lt $line.Length -and $line[$index + 2] -eq '"') {
                $inRaw = $true; $index += 3; continue
            }
            if ($ch -eq '"') { $inString = $true; $index++; continue }
            if ($ch -eq "'") {
                # 字符字面量：跳过直到配对引号，避免 ' 被当成代码
                $index++
                while ($index -lt $line.Length -and $line[$index] -ne "'") {
                    if ($line[$index] -eq '\') { $index++ }
                    $index++
                }
                $index++
                continue
            }
            [void]$builder.Append($ch)
            $index++
        }
        $result.Add($builder.ToString())
    }
    return $result
}

function Test-FileHeader {
    param([string[]]$Lines)
    $head = ($Lines | Select-Object -First 15) -join "`n"
    return ($head -match '/\*') -and ($head -match $Cjk)
}

function Test-HasKdoc {
    param([string[]]$RawLines, [int]$Index)
    # 只看紧邻签名上方的 8 行：KDoc 以 */ 结尾，注释体以 * 或 /* 开头
    for ($k = $Index - 1; $k -ge 0 -and $k -ge $Index - 8; $k--) {
        $text = $RawLines[$k].Trim()
        if ($text -eq '') { continue }
        if ($text -match '^\*/$' -or $text -match '/\*.*\*/') { return $true }
        if ($text -match '^\*' -or $text -match '^/\*') { continue }
        return $false
    }
    return $false
}

function Find-Functions {
    param([string[]]$CodeLines, [string[]]$RawLines)
    $functions = @()
    $depth = 0
    $current = $null
    $keywordPattern = '^\s*(if|when|for|while|try|catch|else|do)\b'
    $signaturePattern = '^\s*(@\w+\s*)*(?:(?:private|internal|public|protected|suspend|inline|operator|override|tailrec|infix)\s+)*fun\s'

    for ($i = 0; $i -lt $CodeLines.Count; $i++) {
        $code = $CodeLines[$i]

        if ($null -eq $current -and $code -match $signaturePattern) {
            $name = 'anonymous'
            if ($code -match 'fun\s+(?:<[^>]*>\s*)?([A-Za-z_][\w.]*)') { $name = $Matches[1].Split('.')[-1] }
            $isPublic = ($code -notmatch '^\s*(@\w+\s*)*(?:private|internal)\s')
            $current = [pscustomobject]@{
                Name = $name; Start = $i; Depth = $depth; Open = $null
                MaxNesting = 0; Length = 0; IsPublic = $isPublic
                HasKdoc = (Test-HasKdoc -RawLines $RawLines -Index $i)
            }
        }

        foreach ($ch in $code.ToCharArray()) {
            if ($ch -eq '{') {
                if ($null -ne $current -and $null -eq $current.Open) { $current.Open = $depth }
                $depth++
            } elseif ($ch -eq '}') {
                $depth--
                if ($null -ne $current -and $null -ne $current.Open -and $depth -le $current.Open) {
                    $current.Length = $i - $current.Start + 1
                    $functions += $current
                    $current = $null
                }
            }
        }

        if ($null -ne $current -and $null -ne $current.Open) {
            $nest = $depth - $current.Open
            if ($code -match $keywordPattern) { $nest++ }
            if ($nest -gt $current.MaxNesting) { $current.MaxNesting = $nest }
        }
    }

    # 未闭合（例如单表达式函数无大括号）时按到文件末尾计
    if ($null -ne $current) {
        $current.Length = $CodeLines.Count - $current.Start
        $functions += $current
    }
    return $functions
}

$files = @(Get-KotlinFiles -Candidates $Path -RepoRoot $Root)
if ($files.Count -eq 0) {
    Write-Host '没有找到需要检查的 Kotlin 文件（Fork 命名空间为空）。' -ForegroundColor Yellow
    exit 0
}

$rows = @()
$failed = $false

foreach ($file in $files) {
    $rel = $file.Substring($Root.Length).TrimStart([char[]]@('\', '/')).Replace('\', '/')
    $raw = @(Get-Content -LiteralPath $file -Encoding utf8)
    $code = @(Get-CodeLines -Lines $raw)

    $vetoes = @()
    for ($i = 0; $i -lt $raw.Count; $i++) {
        $rawLine = $raw[$i]
        $codeLine = $code[$i]
        $lineNo = $i + 1
        if ($rawLine -match '^(<{7}|={7}|>{7})( |$)') { $vetoes += "第 $lineNo 行：冲突标记" }
        if ($rawLine -match '(?<![\w"])TODO(?![\w"])|FIXME') { $vetoes += "第 $lineNo 行：TODO/FIXME" }
        if ($codeLine -match '!!(?!\s*\.)') { $vetoes += "第 $lineNo 行：!! 强制解包" }
        if ($codeLine -match '\bGlobalScope\b') { $vetoes += "第 $lineNo 行：GlobalScope" }
        if ($codeLine -match '\bprintln\s*\(') { $vetoes += "第 $lineNo 行：println 调试输出" }
        if ($codeLine -match 'catch\s*\([^)]*\)\s*\{\s*\}') { $vetoes += "第 $lineNo 行：空 catch" }
        if ($rawLine -match '(?i)(api_hash|bot_token|session)\s*=\s*"[^"]{16,}"') { $vetoes += "第 $lineNo 行：疑似密钥" }
    }

    $functions = @(Find-Functions -CodeLines $code -RawLines $raw)
    $maxNesting = if ($functions.Count -gt 0) { ($functions | Measure-Object -Property MaxNesting -Maximum).Maximum } else { 0 }
    $longest = if ($functions.Count -gt 0) {
        $functions | Sort-Object -Property Length -Descending | Select-Object -First 1
    } else { @{ Name = '—'; Length = 0 } }
    $headerOk = Test-FileHeader -Lines $raw
    $missingKdoc = @($functions | Where-Object { $_.IsPublic -and -not $_.HasKdoc } | ForEach-Object { $_.Name })

    $problems = @()
    if (-not $headerOk) { $problems += '缺少文件头中文注释' }
    if ($maxNesting -gt $MaxNesting) { $problems += "嵌套 $maxNesting > $MaxNesting" }
    if ($longest.Length -gt $MaxFunctionLines) { $problems += "函数 $($longest.Name) $($longest.Length) 行 > $MaxFunctionLines" }
    if ($raw.Count -gt $MaxFileLines) { $problems += "文件 $($raw.Count) 行 > $MaxFileLines" }
    if (@($missingKdoc).Count -gt 0) { $problems += "公开函数缺 KDoc：$($missingKdoc -join ', ')" }
    if (@($vetoes).Count -gt 0) { $problems += "否决项 $(@($vetoes).Count) 处" }

    if (@($problems).Count -gt 0) {
        $failed = $true
        $rows += [pscustomobject]@{
            文件 = $rel; 行数 = $raw.Count; 最大嵌套 = $maxNesting
            最长函数 = "$($longest.Name)($($longest.Length))"; 结论 = '不通过'
        }
        Write-Host "`n[$rel]" -ForegroundColor Red
        $problems | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
        $vetoes | ForEach-Object { Write-Host "    * $_" -ForegroundColor Yellow }
    } else {
        $rows += [pscustomobject]@{
            文件 = $rel; 行数 = $raw.Count; 最大嵌套 = $maxNesting
            最长函数 = "$($longest.Name)($($longest.Length))"; 结论 = '通过'
        }
    }
}

$rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

if ($failed) {
    Write-Host 'score-kotlin 失败：先修复上述问题，再进入 10 分制评分。' -ForegroundColor Red
    Write-Host '对应评分影响：维度2 上限下调至 50%，维度3 上限下调至 25%，否决项直接 0 分。' -ForegroundColor Yellow
    exit 1
}

Write-Host "score-kotlin 通过：$($files.Count) 个文件全部满足硬指标。" -ForegroundColor Green
exit 0
