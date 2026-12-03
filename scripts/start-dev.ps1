# ============================================================
# Start dev servers (backend + user frontend, admin served under /admin/).
# Windows PowerShell
# Usage:
#   .\scripts\start-dev.ps1
#   .\scripts\start-dev.ps1 -ApiKey sk-xxxx    (or set env DEEPSEEK_API_KEY)
#   .\scripts\start-dev.ps1 -NoAdmin           (skip building the admin console)
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\start-dev.ps1
#
# Opens two new PowerShell windows:
#   backend  -> mvn spring-boot:run  (http://localhost:8080)
#   frontend -> npm run dev          (http://localhost:5173)
#
# The admin console is NOT a separate dev server. It is built once and copied
# into frontend/public/admin, so the user-facing dev server serves it at
# http://localhost:5173/admin/ - same origin, no extra port, no extra CORS entry.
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
# NOTE: Join-Path takes a single -ChildPath. The multi-segment form
# (Join-Path a b c) only exists in PowerShell 7+; this script must also run on
# Windows PowerShell 5.1, so segments are nested instead.
$AdminInPublic = Join-Path (Join-Path $FrontendDir "public") "admin"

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

# ---------- 2. build admin console into frontend/public/admin ----------
# Only rebuilt when missing or older than the admin sources, so the usual
# "start dev and iterate on the user frontend" loop stays fast.
$hasAdmin = $false
if (-not $NoAdmin) {
    $hasAdmin = Ensure-NodeModules -Dir $AdminDir -Name "admin"
    if ($hasAdmin) {
        $needsBuild = -not (Test-Path (Join-Path $AdminInPublic "index.html"))
        if (-not $needsBuild) {
            $builtAt = (Get-Item (Join-Path $AdminInPublic "index.html")).LastWriteTimeUtc
            $newer = Get-ChildItem -Path (Join-Path $AdminDir "src") -Recurse -File |
                Where-Object { $_.LastWriteTimeUtc -gt $builtAt } |
                Select-Object -First 1
            if ($newer) { $needsBuild = $true }
        }

        if ($needsBuild) {
            Write-Host "==> Building admin console (copies into frontend/public/admin)..."
            Push-Location $AdminDir
            npm run build
            $code = $LASTEXITCODE
            Pop-Location
            if ($code -ne 0) {
                Write-Host "Admin build failed. Admin console will be unavailable."
                $hasAdmin = $false
            }
        }
        else {
            Write-Host "==> Admin console is up to date, skipping build."
        }
    }
}

# ---------- 3. backend window ----------
Write-Host "==> Opening backend window (Spring Boot, port 8080)..."
if ($ApiKey) {
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "`$env:DEEPSEEK_API_KEY='$ApiKey'; Set-Location '$BackendDir'; mvn spring-boot:run"
}
else {
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "Set-Location '$BackendDir'; mvn spring-boot:run"
}

# ---------- 4. user frontend window ----------
if ($hasFrontend) {
    Write-Host "==> Opening user frontend window (Vite, port 5173)..."
    Start-Process powershell -ArgumentList '-NoExit', '-Command',
        "Set-Location '$FrontendDir'; npm run dev"
}

Write-Host ""
if ($hasFrontend) { Write-Host "User  : http://localhost:5173  (API proxied to http://localhost:8080)" }
if ($hasAdmin) { Write-Host "Admin : http://localhost:5173/admin/  (same origin, no extra port)" }
Write-Host "Backend: http://localhost:8080"
Write-Host ""
Write-Host "Remember to have MySQL running and the DB initialized first (see README)."
Write-Host "The initial admin password is RANDOM and is printed ONCE in the backend log"
Write-Host "on first startup - look for 'initial admin' lines there."
Write-Host ""
Write-Host "Press any key to close this window (the dev windows keep running)..."
$null = $Host.UI.RawUI.ReadKey("NoEcho,IncludeKeyDown")