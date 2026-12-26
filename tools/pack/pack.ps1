$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'pack.py'
if (Get-Command py.exe -ErrorAction SilentlyContinue) {
    & py.exe -3 $scriptPath @args
} else {
    & python.exe $scriptPath @args
}
exit $LASTEXITCODE
