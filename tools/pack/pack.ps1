$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'pack.py'
if (Get-Command python.exe -ErrorAction SilentlyContinue) {
    & python.exe $scriptPath @args
} else {
    & py.exe -3 $scriptPath @args
}
exit $LASTEXITCODE
