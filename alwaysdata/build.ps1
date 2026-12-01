$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$site = Join-Path $PSScriptRoot 'root'

Push-Location (Join-Path $root 'client')
try {
    & npm run build
    if ($LASTEXITCODE -ne 0) { throw 'Angular build failed.' }
}
finally {
    Pop-Location
}

New-Item -ItemType Directory -Force $site | Out-Null
Get-ChildItem -LiteralPath (Join-Path $root 'client/dist') -Exclude 'prerendered-routes.json' |
    Copy-Item -Destination $site -Recurse -Force
New-Item -ItemType Directory -Force (Join-Path $site 'api') | Out-Null
Copy-Item (Join-Path $PSScriptRoot 'site/api/*') (Join-Path $site 'api') -Recurse -Force
$index = Join-Path $site 'index.html'
$html = [System.IO.File]::ReadAllText($index) -replace "`r`r`n", "`n" -replace "`r`n", "`n"
[System.IO.File]::WriteAllText($index, $html, [System.Text.UTF8Encoding]::new($false))
