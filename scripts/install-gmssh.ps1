# ============================================================
# GMSSH setup helper for Windows (PowerShell)
#
# GMSSH's official Windows distribution is a DESKTOP CLIENT, not a
# server-side binary: the self-hosted offline package only ships Linux
# x86/arm builds (gs_main). So on Windows there are three ways to use it:
#
#   1. Desktop client (recommended)  -- download from https://www.gm.cn/download
#   2. Web version                   -- https://web.gm.cn/newweb/  (no install)
#   3. Run the self-hosted Linux build in Docker Desktop, which this
#      script can do for you (it just calls docker compose).
#
# This script does NOT fake a native Windows install. It detects Docker,
# offers the container route, otherwise opens the download page.
#
# Usage:
#   .\scripts\install-gmssh.ps1              # interactive
#   .\scripts\install-gmssh.ps1 -Docker      # force the Docker route
#   .\scripts\install-gmssh.ps1 -Download    # only open the download page
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\install-gmssh.ps1
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

param(
    [switch]$Docker,
    [switch]$Download,
    [int]$Port = 8081
)

$ErrorActionPreference = "Stop"

$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$DownloadPage = "https://www.gm.cn/download"
$WebVersion = "https://web.gm.cn/newweb/#/"

function Write-Step($msg) { Write-Host "[*] $msg" -ForegroundColor Cyan }
function Write-Ok($msg) { Write-Host "[+] $msg" -ForegroundColor Green }
function Write-Warn($msg) { Write-Host "[!] $msg" -ForegroundColor Yellow }

# ---------- Download-page only ----------
if ($Download) {
    Write-Step "Opening the GMSSH download page: $DownloadPage"
    Start-Process $DownloadPage
    Write-Ok "Download and install the Windows client, then add your servers there."
    Write-Host "    Web version (no install): $WebVersion"
    exit 0
}

# ---------- Probe Docker ----------
function Test-DockerReady {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { return $false }
    # `docker version` fails fast when the daemon (Docker Desktop) is not running
    $null = & docker version --format "{{.Server.Version}}" 2>&1
    return ($LASTEXITCODE -eq 0)
}

$dockerReady = Test-DockerReady

if (-not $Docker) {
    Write-Host ""
    Write-Host "GMSSH on Windows - choose one of:" -ForegroundColor White
    Write-Host "  1) Desktop client  (native, recommended)  -> $DownloadPage"
    Write-Host "  2) Web version     (no install)           -> $WebVersion"
    if ($dockerReady) {
        Write-Host "  3) Docker Desktop  (runs the self-hosted Linux build here, port $Port)"
    }
    else {
        Write-Host "  3) Docker Desktop  (unavailable: docker daemon not running)"
    }
    Write-Host ""
    $choice = Read-Host "Enter 1/2/3 (default 1)"
    if ([string]::IsNullOrWhiteSpace($choice)) { $choice = "1" }

    switch ($choice) {
        "1" { Write-Step "Opening download page..."; Start-Process $DownloadPage; exit 0 }
        "2" { Write-Step "Opening web version..."; Start-Process $WebVersion; exit 0 }
        "3" { $Docker = $true }
        default { Write-Warn "Unrecognized choice, opening download page."; Start-Process $DownloadPage; exit 0 }
    }
}

# ---------- Docker route ----------
if (-not $dockerReady) {
    Write-Warn "Docker is not available or the daemon is not running."
    Write-Warn "Start Docker Desktop first, then re-run: .\scripts\install-gmssh.ps1 -Docker"
    Write-Host  "Alternatively use the desktop client: $DownloadPage"
    exit 1
}

Set-Location $RootDir

$envFile = Join-Path $RootDir ".env"
if (-not (Test-Path $envFile)) {
    Write-Warn ".env not found. Copy the template first:"
    Write-Warn "  copy .env.example .env"
    Write-Warn "Then fill in MYSQL_ROOT_PASSWORD and DEEPSEEK_API_KEY, and re-run this script."
    exit 1
}

# Make sure the compose file exposes the requested host port and that the
# main app knows where GMSSH lives (the "Open GMSSH" button reads it).
$envText = Get-Content $envFile -Raw
$changed = $false

if ($envText -match "(?m)^\s*GMSSH_PORT\s*=") {
    $envText = [regex]::Replace($envText, "(?m)^\s*GMSSH_PORT\s*=.*$", "GMSSH_PORT=$Port")
}
else {
    $envText = $envText.TrimEnd() + "`r`n`r`n# GMSSH (added by install-gmssh.ps1)`r`nGMSSH_PORT=$Port`r`n"
}
$changed = $true

$gmsshUrl = "http://127.0.0.1:$Port"
if ($envText -match "(?m)^\s*HARNESS_GMSSH_URL\s*=") {
    $envText = [regex]::Replace($envText, "(?m)^\s*HARNESS_GMSSH_URL\s*=.*$", "HARNESS_GMSSH_URL=$gmsshUrl")
}
else {
    $envText = $envText.TrimEnd() + "`r`nHARNESS_GMSSH_URL=$gmsshUrl`r`n"
}
$changed = $true

if ($changed) {
    # UTF8 without BOM: docker compose parses the first key strictly and a
    # BOM would corrupt it.
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($envFile, $envText, $utf8NoBom)
    Write-Ok "Updated .env: GMSSH_PORT=$Port, HARNESS_GMSSH_URL=$gmsshUrl"
}

Write-Step "Building and starting the gmssh container (first build downloads ~40MB)..."
& docker compose --profile gmssh up -d --build
if ($LASTEXITCODE -ne 0) {
    Write-Warn "docker compose failed. Common causes:"
    Write-Warn "  - Package download timed out: set GMSSH_PKG_PROXY=https://ghfast.top/ in .env"
    Write-Warn "  - Port $Port already in use: pick another with -Port 9000"
    exit 1
}

Write-Step "Waiting for GMSSH to become ready..."
$ready = $false
for ($i = 0; $i -lt 30; $i++) {
    try {
        $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$Port/" -UseBasicParsing -TimeoutSec 3
        if ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 400) { $ready = $true; break }
    }
    catch { Start-Sleep -Seconds 1 }
}

if ($ready) {
    Write-Ok "GMSSH is up: $gmsshUrl"
    Write-Host "    The main app shows an 'Open GMSSH' button in the header and in Settings - Servers."
    Write-Host "    Restart the backend so it picks up HARNESS_GMSSH_URL:"
    Write-Host "      docker compose up -d --force-recreate backend"
    Start-Process $gmsshUrl
}
else {
    Write-Warn "GMSSH did not respond within 30s. Check logs:"
    Write-Warn "  docker compose logs --tail=100 gmssh"
    exit 1
}