# Run from a checkout with the desktop and rules-tests npm dependencies installed.
$ErrorActionPreference = 'Stop'
function Invoke-CheckedStep([string] $Program, [string[]] $Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program failed ($LASTEXITCODE)" }
}
Push-Location $PSScriptRoot
try {
    Invoke-CheckedStep cargo @('fmt','--manifest-path','src-tauri/Cargo.toml','--','--check')
    Invoke-CheckedStep cargo @('test','--manifest-path','src-tauri/Cargo.toml','--locked','-j','2')
    Invoke-CheckedStep npm.cmd @('test')
    Invoke-CheckedStep npm.cmd @('run','build')
    Invoke-CheckedStep node @('tests/smoke.mjs')
    Set-Location ..
    Invoke-CheckedStep npx.cmd @('--yes','firebase-tools@13.35.1','emulators:exec','--only','firestore','--project','demo-akub','node rules-tests/room.test.mjs')
    Write-Output 'Deletion verification passed'
} finally {
    Pop-Location
}