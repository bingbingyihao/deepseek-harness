# ============================================================
# Start dev servers (backend + frontend) for development.
# Windows PowerShell
# Usage:
#   .\scripts\start-dev.ps1
#   .\scripts\start-dev.ps1 -ApiKey sk-xxxx    (or set env DEEPSEEK_API_KEY)
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\start-dev.ps1
#
# Opens two new PowerShell windows:
#   backend  -> mvn spring-boot:run  (http://localhost:8080)
#   frontend -> npm run dev          (http://localhost:5173)
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

param([string]$ApiKey = $env:DEEPSEEK_API_KEY)

Set-Location -Path (Join-Path $PSScriptRoot "..")
$RootDir = (Get-Location).Path
$BackendDir = Join-Path $RootDir "backend"
$FrontendDir = Join-Path $RootDir "frontend"

# ---------- 1. first-run frontend install ----------
if (-not (Test-Path (Join-Path $FrontendDir "node_modules"))) {
    Write-Host "==> Installing frontend dependencies (first run)..."
    Set-Location $FrontendDir
    npm install
    if ($LASTEXITCODE -ne 0) {
        Write-Host "npm install failed for frontend."
        exit 1
    }
    Set-Location $RootDir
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

# ---------- 3. frontend window ----------
Write-Host "==> Opening frontend window (Vite, port 5173)..."
Start-Process powershell -ArgumentList '-NoExit', '-Command',
    "Set-Location '$FrontendDir'; npm run dev"

Write-Host ""
Write-Host "Frontend: http://localhost:5173  (API proxied to http://localhost:8080)"
Write-Host "Backend:  http://localhost:8080"
Write-Host "Remember to have MySQL running and the DB initialized first (see README)."
Write-Host ""
Write-Host "Press any key to close this window (the two dev windows keep running)..."
$null = $Host.UI.RawUI.ReadKey("NoEcho,IncludeKeyDown")
