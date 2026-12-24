$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    python scripts/sandbox.py smoke @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
