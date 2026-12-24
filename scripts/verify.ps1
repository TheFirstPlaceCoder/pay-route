$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $reports = if ($env:PAYROUTE_REPORT_DIR) { $env:PAYROUTE_REPORT_DIR } else { 'test-reports/host' }
    New-Item -ItemType Directory -Path $reports -Force | Out-Null
    $mavenArgs = @('-B', 'clean', 'verify')
    if ($env:PAYROUTE_TEST_DB) {
        Write-Output 'Compose test services selected. Host broker pause test is excluded in this runner.'
        $mavenArgs += '-DexcludedGroups=host-broker'
    } else {
        docker info --format '{{.ServerVersion}}'
        if ($LASTEXITCODE -ne 0) { throw 'Full verification requires a running Docker engine for Testcontainers.' }
    }
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $ErrorActionPreference = 'Continue'
    & .\mvnw.cmd @mavenArgs @args *> (Join-Path $reports 'maven.log')
    $code = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    Get-Content -LiteralPath (Join-Path $reports 'maven.log')
    foreach ($source in @('target/surefire-reports', 'target/failsafe-reports', 'target/site/jacoco', 'target/checkstyle-result.xml')) {
        if (Test-Path -LiteralPath $source) { Copy-Item -LiteralPath $source -Destination $reports -Recurse -Force }
    }
    "exit=$code elapsed_seconds=$([math]::Round($sw.Elapsed.TotalSeconds, 2))" |
        Tee-Object -FilePath (Join-Path $reports 'result.txt')
    exit $code
} finally {
    Pop-Location
}
