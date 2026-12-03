$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

Push-Location (Join-Path $root 'client')
try {
    & npm run build
    if ($LASTEXITCODE -ne 0) { throw 'Angular build failed.' }
}
finally {
    Pop-Location
}

Push-Location (Join-Path $root 'server')
try {
    & .\mvnw.cmd -B clean package
    if ($LASTEXITCODE -ne 0) { throw 'Java build or tests failed.' }
    Get-Item -LiteralPath 'target/demo-0.0.1-SNAPSHOT.jar'
} finally {
    Pop-Location
}
