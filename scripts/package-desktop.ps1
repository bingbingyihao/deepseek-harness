# ============================================================
# One-click desktop packaging script (Windows PowerShell)
# Usage:
#   .\scripts\package-desktop.ps1              build NSIS installer
#   .\scripts\package-desktop.ps1 -Mirror      use CN mirrors for downloads
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\package-desktop.ps1
#
# Steps: 1) build backend jar (mvn package)
#        2) ensure frontend + desktop deps
#        3) build frontend assets, copy resources, run electron-builder (NSIS)
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

param([switch]$Mirror)

Set-Location -Path (Join-Path $PSScriptRoot "..")

$Failed = $false

function Step([string]$Message) {
    Write-Host ""
    Write-Host "==> $Message"
}

# ---------- 0. optional CN mirrors & signing ----------
if ($Mirror) {
    $env:ELECTRON_MIRROR = "https://npmmirror.com/mirrors/electron/"
    $env:ELECTRON_BUILDER_BINARIES_MIRROR = "https://npmmirror.com/mirrors/electron-builder-binaries/"
    Write-Host "Using CN mirrors for Electron downloads."
}
# unsigned build: do not auto-discover a local code-signing certificate
$env:CSC_IDENTITY_AUTO_DISCOVERY = "false"

# ---------- 1. backend jar ----------
Step "[1/3] Build backend jar (backend)"
Set-Location backend
if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) {
    Write-Host "mvn not found. Please install Maven 3.6+ first."
    $Failed = $true
}
else {
    mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { $Failed = $true }
}
Set-Location ..

# ---------- 2. install deps if missing ----------
Step "[2/3] Install dependencies if missing (frontend + desktop)"
Set-Location frontend
if (-not (Test-Path "node_modules")) {
    npm install
    if ($LASTEXITCODE -ne 0) { $Failed = $true }
}
Set-Location ..
Set-Location desktop
if (-not (Test-Path "node_modules")) {
    npm install
    if ($LASTEXITCODE -ne 0) { $Failed = $true }
}

# ---------- 3. build & package ----------
Step "[3/3] Build frontend resources and NSIS installer (desktop)"
if (-not $Failed) {
    npm run dist
    if ($LASTEXITCODE -ne 0) { $Failed = $true }
}
Set-Location ..

Write-Host ""
if ($Failed) {
    Write-Host "Packaging finished with failures. Check the output above."
    Write-Host ""
    Write-Host "If the failure mentions 'symbolic link / privilege', enable"
    Write-Host "Windows Developer Mode (Settings > System > For developers)"
    Write-Host "or re-run this script from an elevated PowerShell."
    exit 1
}

$installer = Get-ChildItem -Path "desktop/dist" -Filter "*.exe" -ErrorAction SilentlyContinue `
    | Where-Object { $_.Name -notlike "*unpacked*" } `
    | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if ($installer) {
    Write-Host "Installer created: $($installer.FullName)"
}
else {
    Write-Host "Package completed, but no installer .exe found under desktop/dist."
    Write-Host "Unpacked app should exist at desktop/dist/win-unpacked."
}
