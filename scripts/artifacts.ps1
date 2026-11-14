[CmdletBinding()]
param(
    [ValidateSet('status', 'link', 'unlink', 'verify', 'manifest')]
    [string]$Action = 'status'
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$project = Split-Path $repo -Leaf
$artifactRoot = Join-Path (Join-Path (Split-Path $repo -Parent) 'Artifacts') $project

$directoryMappings = @(
    '.codex-attachments',
    '.gradle',
    '.idea',
    '.kotlin',
    '.oil-ui',
    'app/build',
    'app/offline-replay-output',
    'build',
    'work',
    'third_party'
)
$fileMappings = @('local.properties')
$privateFileMappings = @(
    'taskbook.md',
    'docs/acceptance_matrix_coverage.md',
    'docs/audit-fix-2026-10-31.md',
    'docs/build.md',
    'docs/downloadfile-12.md',
    'docs/downloadfile-13.md',
    'docs/environment_installation.md',
    'docs/fixes_and_historical_fx_v06.md',
    'docs/implementation-status-2026-11-01.md',
    'docs/implementation-status-2026-11-02.md',
    'docs/implementation_status.md',
    'docs/labor_review.md',
    'docs/ledger_reconciliation_validation_v3.py',
    'docs/offline-replay-baseline.md',
    'docs/offline-replay-verification.md',
    'docs/reconciliation_and_cmb_pdf_v05.md',
    'docs/s7-strict-verification.md',
    'docs/transaction_ui_v03.md',
    'docs/ui-audit-2026-10-30.md',
    'docs/v015-list-visibility.md',
    'docs/v016-organize-navigation-and-rule-catalog.md',
    'docs/v07_labor_result.md',
    'docs/v08_labor_result.md',
    'docs/v08_statistics_filters.md',
    'docs/v09_ui_and_reconciliation.md',
    'docs/verification_v02.md',
    'docs/verification_v03.md',
    'docs/verification_v05.md',
    'docs/verification_v06.md',
    'docs/verification_v07.md',
    'docs/verification_v08.md',
    'docs/verification_v09.md',
    'docs/acceptance_tests.md',
    'docs/cmb_poc.md',
    'docs/email-account-sync-implementation.md',
    'docs/poc_plan.md',
    'docs/source_task_brief.md',
    'docs/user_setup_checklist.md',
    'research/open_source_audit.md'
)

function Get-ArtifactStats([string]$path) {
    $files = @(Get-ChildItem -LiteralPath $path -File -Recurse -Force -ErrorAction SilentlyContinue)
    $bytes = ($files | Measure-Object -Property Length -Sum).Sum
    if ($null -eq $bytes) { $bytes = 0 }
    [pscustomobject]@{ Files = $files.Count; Bytes = [int64]$bytes }
}

function Test-JunctionTarget([string]$path, [string]$target) {
    if (-not (Test-Path -LiteralPath $path)) { return $false }
    $item = Get-Item -LiteralPath $path -Force
    return $item.LinkType -eq 'Junction' -and [string]$item.Target -eq $target
}

function Invoke-Link {
    New-Item -ItemType Directory -Path $artifactRoot -Force | Out-Null
    foreach ($relative in $directoryMappings) {
        $source = Join-Path $repo $relative
        $target = Join-Path $artifactRoot $relative
        if (Test-JunctionTarget $source $target) { continue }
        if (Test-Path -LiteralPath $source) {
            throw "源路径已存在且不是目标联接，请先核对后再迁移：$source"
        }
        if (-not (Test-Path -LiteralPath $target)) {
            Write-Output "产物缺失，跳过联接：$target"
            continue
        }
        New-Item -ItemType Junction -Path $source -Target $target | Out-Null
    }
    foreach ($relative in ($fileMappings + $privateFileMappings)) {
        $source = Join-Path $repo $relative
        $target = Join-Path $artifactRoot $relative
        if (Test-Path -LiteralPath $target) {
            $kind = if ($privateFileMappings -contains $relative) { '私人/试验记录' } else { '文件配置' }
            Write-Output "$kind 保留在产物库：$target"
            if (Test-Path -LiteralPath $source) {
                Write-Output "仓库侧文件未自动创建（Windows 非管理员不能创建文件符号链接）：$source"
            }
        }
    }
}

function Invoke-Unlink {
    foreach ($relative in $directoryMappings) {
        $source = Join-Path $repo $relative
        if (-not (Test-Path -LiteralPath $source)) { continue }
        $item = Get-Item -LiteralPath $source -Force
        if ($item.LinkType -ne 'Junction') {
            throw "拒绝删除非联接路径：$source"
        }
        & cmd.exe /c "rmdir `"$source`"" | Out-Null
        if (Test-Path -LiteralPath $source) { throw "删除联接失败：$source" }
    }
    foreach ($relative in ($fileMappings + $privateFileMappings)) {
        $source = Join-Path $repo $relative
        if (Test-Path -LiteralPath $source) {
            $item = Get-Item -LiteralPath $source -Force
            if ($item.LinkType) { Remove-Item -LiteralPath $source -Force }
        }
    }
}

function Invoke-Status {
    Write-Output "仓库：$repo"
    Write-Output "产物库：$artifactRoot"
    foreach ($relative in ($directoryMappings + $fileMappings + $privateFileMappings)) {
        $source = Join-Path $repo $relative
        $target = Join-Path $artifactRoot $relative
        $sourceItem = if (Test-Path -LiteralPath $source) { Get-Item -LiteralPath $source -Force } else { $null }
        $targetExists = Test-Path -LiteralPath $target
        $stats = if ($targetExists) { Get-ArtifactStats $target } else { [pscustomobject]@{ Files = 0; Bytes = 0 } }
        [pscustomobject]@{
            Path = $relative
            Source = if ($sourceItem) { "$($sourceItem.LinkType) -> $($sourceItem.Target)" } else { 'missing' }
            Artifact = if ($targetExists) { 'present' } else { 'missing' }
            Files = $stats.Files
            Bytes = $stats.Bytes
        }
    }
}

function Invoke-Verify {
    $errors = New-Object System.Collections.Generic.List[string]
    if (-not (Test-Path -LiteralPath $artifactRoot)) { $errors.Add("产物库不存在：$artifactRoot") }
    foreach ($relative in $directoryMappings) {
        $source = Join-Path $repo $relative
        $target = Join-Path $artifactRoot $relative
        if (-not (Test-Path -LiteralPath $target)) { $errors.Add("产物缺失：$target"); continue }
        if (-not (Test-JunctionTarget $source $target)) { $errors.Add("仓库路径不是指向产物库的 junction：$source") }
    }
    foreach ($relative in ($fileMappings + $privateFileMappings)) {
        $target = Join-Path $artifactRoot $relative
        if (-not (Test-Path -LiteralPath $target)) { $errors.Add("产物缺失：$target") }
        $source = Join-Path $repo $relative
        if (Test-Path -LiteralPath $source) {
            $item = Get-Item -LiteralPath $source -Force
            if (-not $item.LinkType) { $errors.Add("仓库内仍有被忽略的实体文件：$source") }
        }
    }
    if ($errors.Count -gt 0) {
        $errors | ForEach-Object { Write-Error $_ }
        exit 1
    }
    Write-Output 'ARTIFACTS_OK'
}

function Invoke-Manifest {
    New-Item -ItemType Directory -Path $artifactRoot -Force | Out-Null
    $rows = foreach ($relative in ($directoryMappings + $fileMappings + $privateFileMappings)) {
        $target = Join-Path $artifactRoot $relative
        if (-not (Test-Path -LiteralPath $target)) { continue }
        $stats = Get-ArtifactStats $target
        $regenerable = switch ($relative) {
            '.codex-attachments' { 'no' }
            '.oil-ui' { 'yes' }
            'docs/downloadfile-12.md' { 'no' }
            'docs/downloadfile-13.md' { 'no' }
            'docs/ledger_reconciliation_validation_v3.py' { 'partial' }
            'work' { 'partial' }
            'local.properties' { 'yes' }
            default { 'yes' }
        }
        $purpose = if ($privateFileMappings -contains $relative) { 'private experiment record' } else { 'ignored local artifact' }
        [pscustomobject]@{ repo_path = $relative; files = $stats.Files; bytes = $stats.Bytes; purpose = $purpose; regenerable = $regenerable }
    }
    $rows | Export-Csv -LiteralPath (Join-Path $artifactRoot 'MANIFEST.csv') -NoTypeInformation -Encoding UTF8
    Write-Output (Join-Path $artifactRoot 'MANIFEST.csv')
}

switch ($Action) {
    'status' { Invoke-Status }
    'link' { Invoke-Link }
    'unlink' { Invoke-Unlink }
    'verify' { Invoke-Verify }
    'manifest' { Invoke-Manifest }
}
