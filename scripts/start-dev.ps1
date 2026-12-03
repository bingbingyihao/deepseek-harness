# ============================================================
# Start dev servers (backend + user frontend + admin frontend).
# Windows PowerShell
# Usage:
#   .\scripts\start-dev.ps1
#   .\scripts\start-dev.ps1 -ApiKey sk-xxxx    (or set env DEEPSEEK_API_KEY)
#   .\scripts\start-dev.ps1 -NoAdmin           (skip the admin frontend)
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\start-dev.ps1
#
# Opens three new PowerShell windows:
#   backend  -> mvn spring-boot:run  (http://localhost:8080)
#   frontend -> npm run dev          (http://localhost:5173)
#   admin    -> npm run dev          (http://localhost:5174)
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

param(
    [string]$ApiKey = $env:DEEPSEEK_API_KEY,
    [switch]$NoAdmin
)

Set-Location -Path (Join-Path $PSScriptRoot "..")
$RootDir = (Get-Location).Path
$BackendDir = Join-Path $RootDir "backend"
$FrontendDir = Join-Path $RootDir "frontend"
$AdminDir = Join-Path $RootDir "admin"

# ---------- helper: ensure dependencies installed ----------
function Ensure-NodeModules {
    param([string]$Dir, [string]$Name)

    if (-not (Test-Path $Dir)) {
        Write-Host "==> Skipping $Name (directory not found: $Dir)"
        return $false
    }
    if (-not (Test-Path (Join-Path $Dir "node_modules"))) {
        Write-Host "==> Installing $Name dependencies (first run)..."
        Push-Location $Dir
        npm install
        $code = $LASTEXITCODE
        Pop-Location
        if ($code -ne 0) {
            Write-Host "npm install failed for $Name."
            return $false
        }
    }
    return $true
}

# ---------- 1. first-run install ----------
$hasFrontend = Ensure-NodeModules -Dir $FrontendDir -Name "frontend"
$hasAdmin = $false
if (-not $NoAdmin) {
    $hasAdmin = Ensure-NodeModules -Dir $AdminDir -Name "admin"
}

# ---------- 2. backend window ----------
Write-Host "==> Opening backend window (Spring Boot, port 8080)..."
if ($ApiKey) {
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "`$env:DEEPSEEK_API_KEY='$ApiKey'; Set-Location '$BackendDir'; mvn spring-boot:run"
}
else {
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "Set-Location '$BackendDir'; mvn spring-boot:run"
}

# ---------- 3. user frontend window ----------
if ($hasFrontend) {
    Write-Host "==> Opening user frontend window (Vite, port 5173)..."
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "Set-Location '$FrontendDir'; npm run dev"
}

# ---------- 4. admin frontend window ----------
# The admin UI is a separate Vite project (port 5174) sharing the same backend.
if ($hasAdmin) {
    Write-Host "==> Opening admin frontend window (Vite, port 5174)..."
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "Set-Location '$AdminDir'; npm run dev"
}

Write-Host ""
if ($hasFrontend) { Write-Host "User  : http://localhost:5173  (API proxied to http://localhost:8080)" }
if ($hasAdmin) { Write-Host "Admin : http://localhost:5174  (API proxied to http://localhost:8080)" }
Write-Host "Backend: http://localhost:8080"
Write-Host ""
Write-Host "Remember to have MySQL running and the DB initialized first (see README)."
Write-Host "The initial admin password is RANDOM and is printed ONCE in the backend log"
Write-Host "on first startup - look for 'initial admin' lines there."
Write-Host ""
Write-Host "Press any key to close this window (the dev windows keep running)..."
$null = $Host.UI.RawUI.ReadKey("NoEcho,IncludeKeyDown")