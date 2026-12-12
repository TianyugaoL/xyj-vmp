<#
.SYNOPSIS
    一次性打包所有源码（含 .git）并生成清单
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\pack.ps1
.NOTES
    把本脚本放在项目根目录；dist 会生成在项目同级目录（<name>-dist\）
    优先用系统自带 tar 生成 tar.gz；没有 tar 时降级为 zip
#>

$ErrorActionPreference = 'Stop'

$ScriptDir  = Split-Path -Parent $MyInvocation.MyCommand.Definition
$Name       = Split-Path -Leaf $ScriptDir
$ParentDir  = Split-Path -Parent $ScriptDir
$Stamp      = Get-Date -Format 'yyyyMMdd-HHmmss'

$DistDir     = Join-Path $ParentDir "$Name-dist"
$Staging     = Join-Path $DistDir  ".staging-$Stamp"
$ProjectCopy = Join-Path $Staging  $Name
$ArchiveTar  = Join-Path $DistDir  "$Name-$Stamp.tar.gz"
$ArchiveZip  = Join-Path $DistDir  "$Name-$Stamp.zip"
$ManifestName = 'MANIFEST.txt'

# 不进入包的内容（构建产物 / IDE 文件）
$ExcludeDirs         = @('build', 'out', '.gradle', '.idea')
$ExcludeFileNames    = @('.DS_Store')
$ExcludeFilePatterns = @('*.iml')

New-Item -ItemType Directory -Force -Path $DistDir     | Out-Null
New-Item -ItemType Directory -Force -Path $ProjectCopy | Out-Null

# ---- 1. 复制源码到 staging（robocopy 会保留 .git） ----
Write-Host "[1/3] copying source -> $ProjectCopy"
$roboArgs = @(
    $ScriptDir, $ProjectCopy,
    '/E', '/COPY:DAT', '/DCOPY:DAT', '/R:1', '/W:1',
    '/NFL', '/NDL', '/NJH', '/NJS', '/NP'
)
if ($ExcludeDirs.Count -gt 0) {
    $roboArgs += '/XD'; $roboArgs += $ExcludeDirs
}
$xf = @($ExcludeFileNames) + @($ExcludeFilePatterns)
if ($xf.Count -gt 0) {
    $roboArgs += '/XF'; $roboArgs += $xf
}
& robocopy @roboArgs | Out-Null
# robocopy 退出码：0~7 是成功，>=8 才是失败
if ($LASTEXITCODE -ge 8) { throw "robocopy failed with exit code $LASTEXITCODE" }
$global:LASTEXITCODE = 0

# ---- 2. 生成清单 ----
Write-Host "[2/3] generating manifest"
$ManifestPath = Join-Path $ProjectCopy $ManifestName
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add("# Project  : $Name")
$lines.Add("# Generated: $Stamp")
$lines.Add("# Format   : SIZE_BYTES | MTIME | PATH (relative to project root)")
$lines.Add("# NOTE     : .git is included on purpose.")
$lines.Add("--------------------------------------------------------------")

# 先枚举文件，再写清单 -> 清单文件自身不会出现在清单里
$files = Get-ChildItem -Path $ProjectCopy -Recurse -File -Force |
    Sort-Object { ($_.FullName.Substring($ProjectCopy.Length + 1) -replace '\\','/') }
foreach ($f in $files) {
    $rel = $f.FullName.Substring($ProjectCopy.Length + 1) -replace '\\','/'
    $lines.Add(('{0,12} | {1} | ./{2}' -f `
        $f.Length, `
        $f.LastWriteTime.ToString('yyyy-MM-dd HH:mm:ss'), `
        $rel))
}
$lines | Set-Content -Path $ManifestPath -Encoding UTF8

# ---- 3. 打包 ----
$tar = Get-Command tar.exe -ErrorAction SilentlyContinue
if (-not $tar) { $tar = Get-Command tar -ErrorAction SilentlyContinue }

if ($tar) {
    Write-Host "[3/3] packing -> $ArchiveTar"
    Push-Location $Staging
    try {
        & $tar.Source -czf $ArchiveTar $Name
        if ($LASTEXITCODE -ne 0) { throw "tar failed: $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
    $Archive = $ArchiveTar
} else {
    Write-Host "[3/3] tar not found, packing -> $ArchiveZip (zip fallback)"
    if (Test-Path $ArchiveZip) { Remove-Item $ArchiveZip -Force }
    Compress-Archive -Path $ProjectCopy -DestinationPath $ArchiveZip -CompressionLevel Optimal
    $Archive = $ArchiveZip
}

# 在 dist 里留一份清单副本，方便直接查看
$ManifestCopy = Join-Path $DistDir "$Name-$Stamp-$ManifestName"
Copy-Item $ManifestPath $ManifestCopy -Force

# 清理 staging
Remove-Item -Recurse -Force $Staging

Write-Host ""
Write-Host "OK"
Write-Host "  archive : $Archive"
Write-Host "  manifest: $Name/$ManifestName  (inside archive)"
Write-Host "  copy    : $ManifestCopy"