# Windows entry point. Use Git Bash, not the WSL bash shim.
$ErrorActionPreference = 'Stop'
$git = (Get-Command git.exe -CommandType Application | Select-Object -First 1).Source
$gitRoot = Split-Path -Parent (Split-Path -Parent $git)
$bash = Join-Path $gitRoot 'bin\bash.exe'
if (-not (Test-Path -LiteralPath $bash)) {
    $bash = (Get-Command bash.exe -CommandType Application | Select-Object -First 1).Source
}

function Test-BenchmarkJdk([string]$HomeDir) {
    if (-not $HomeDir) { return $false }
    $release = Join-Path $HomeDir 'release'
    return (Test-Path -LiteralPath $release) -and
        (Test-Path -LiteralPath (Join-Path $HomeDir 'bin\javac.exe')) -and
        (Select-String -LiteralPath $release -Pattern '^JAVA_VERSION="17[."]' -Quiet)
}

$previous = $env:JAVA_HOME
try {
    if ($args -notcontains '--help' -and $args -notcontains '-h' -and
        -not (Test-BenchmarkJdk $previous)) {
        $candidates = @(
            Get-Command javac.exe -CommandType Application -All -ErrorAction SilentlyContinue |
                ForEach-Object { Split-Path -Parent (Split-Path -Parent $_.Source) }
            Get-ChildItem -Directory -Path "$HOME\.jdks", "$env:ProgramFiles\Java" -ErrorAction SilentlyContinue |
                ForEach-Object { $_.FullName }
        )
        $jdk = $candidates | Where-Object { Test-BenchmarkJdk $_ } | Select-Object -First 1
        if (-not $jdk) { throw 'Set JAVA_HOME to a JDK 17 installation.' }
        $env:JAVA_HOME = $jdk
    }
    & $bash (Join-Path $PSScriptRoot 'bench.sh') @args
    exit $LASTEXITCODE
} finally {
    $env:JAVA_HOME = $previous
}
