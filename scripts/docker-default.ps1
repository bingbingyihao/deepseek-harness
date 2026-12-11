# ============================================================
# One-click Docker launcher for DeepSeek Harness.
#
# Three modes, each maps to a compose file combination so you
# never have to edit .env by hand:
#
#   .\scripts\docker-default.ps1     MySQL + Redis   (full stack)
#   .\scripts\docker-default.ps1 -h2      H2 + Redis      (no MySQL)
#   .\scripts\docker-default.ps1 -memory  H2 + in-process (no MySQL, no Redis)
#
# Extra switches:
#   -Down        stop the stack instead of starting it
#   -Logs        follow backend logs after starting
#   -NoBuild     skip --build (reuse existing images)
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\docker-default.ps1
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

param(
    [switch]$h2,
    [switch]$memory,
    [switch]$Down,
    [switch]$Logs,
    [switch]$NoBuild
)

$ErrorActionPreference = 'Stop'

Set-Location -Path (Join-Path $PSScriptRoot "..")

# ---------- helpers ----------
function Fail([string]$Message) {
    Write-Host ""
    Write-Host "ERROR: $Message" -ForegroundColor Red
    exit 1
}

# ---------- preflight: docker ----------
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Fail "docker not found. Install Docker Desktop and make sure 'docker' is on PATH."
}
try {
    docker info *> $null
} catch {
    Fail "Docker daemon is not running. Start Docker Desktop first."
}
if (-not (docker compose version 2>$null)) {
    Fail "docker compose v2 is required ('docker compose', not 'docker-compose')."
}

# ---------- preflight: .env ----------
# docker-compose.yml requires MYSQL_ROOT_PASSWORD (":?" syntax), so compose
# refuses to start without .env. Create one from the template on first run.
if (-not (Test-Path ".env")) {
    if (Test-Path ".env.example") {
        Copy-Item ".env.example" ".env"
        Write-Host "No .env found -- created one from .env.example." -ForegroundColor Yellow
        Write-Host "Please review MYSQL_ROOT_PASSWORD and DEEPSEEK_API_KEY, then re-run." -ForegroundColor Yellow
        exit 0
    }
    Fail "Neither .env nor .env.example exists."
}

# ---------- resolve mode ----------
# -memory implies -h2: memory mode exists to avoid *both* MySQL and Redis,
# so silently keeping MySQL would defeat its purpose.
if ($memory -and -not $h2) {
    Write-Host "-memory implies -h2 (memory mode avoids MySQL and Redis)." -ForegroundColor Yellow
    $h2 = $true
}

# Build the file list as a plain string array. NOTE: do NOT use ArrayList here --
# adding "-f" and filenames separately then joining produced a single concatenated
# token ("-fdocker-compose.yml...") in some PowerShell hosts, which silently dropped
# the third file. Passing one "-f <file>" string per element is unambiguous.
$files = @("docker-compose.yml")
$modeName = "MySQL + Redis"
if ($h2) {
    $files += "docker-compose.h2.yml"
    $modeName = "H2 + Redis"
}
if ($memory) {
    # This override puts redis behind an unused profile, so the redis container
    # is never created. (--scale redis=0 would still create and then stop it.)
    $files += "docker-compose.memory.yml"
    $modeName = "H2 + in-process cache"
}

# Flatten to the exact argv docker expects: -f file1 -f file2 ...
$composeFileArgs = @()
foreach ($f in $files) {
    $composeFileArgs += @("-f", $f)
}

# Env vars for this invocation only; .env on disk is left untouched.
$env:HARNESS_DB_TYPE = if ($h2) { "h2" } else { "mysql" }
$env:HARNESS_CACHE_TYPE = if ($memory) { "memory" } else { "redis" }

Write-Host ""
Write-Host "Mode: $modeName" -ForegroundColor Cyan
Write-Host "Compose files: $($files -join ', ')" -ForegroundColor DarkGray
Write-Host ""

# ---------- down ----------
if ($Down) {
    Write-Host "Stopping stack ..."
    & docker compose @composeFileArgs down
    if ($LASTEXITCODE -ne 0) { Fail "docker compose down failed." }
    Write-Host "Stopped." -ForegroundColor Green
    exit 0
}

# ---------- prune services that this mode does not use ----------
#
# compose profiles only control whether a service is *created*; they never remove
# a container left over from a previous run. Without this step, going from
# `-h2` (Redis on) to `-h2 -memory` (Redis off) would leave the old redis
# container running, making it look like memory mode still needs Redis.
#
# The expected service list is derived from the same flags, so this is idempotent:
# when the mode did not change, there is nothing to remove.
$projectName = if ($env:COMPOSE_PROJECT_NAME) { $env:COMPOSE_PROJECT_NAME } else { "deepseek-harness" }
$expected = @("backend", "frontend")
if (-not $memory) { $expected += "redis" }
if (-not $h2) { $expected += "mysql" }

foreach ($svc in @("mysql", "redis")) {
    $container = "$projectName-$svc"
    $exists = docker ps -a --format "{{.Names}}" 2>$null | Where-Object { $_ -eq $container }
    if ($exists -and ($expected -notcontains $svc)) {
        Write-Host "Removing leftover '$svc' container (not used in this mode) ..." -ForegroundColor DarkGray
        docker rm -f $container *> $null
    }
}

# ---------- up ----------
$upArgs = @("up", "-d")
if (-not $NoBuild) { $upArgs += "--build" }

Write-Host "Starting stack (first build may take a few minutes) ..."
& docker compose @composeFileArgs @upArgs
if ($LASTEXITCODE -ne 0) {
    Fail "docker compose up failed. See the output above."
}

# ---------- report ----------
# Read FRONTEND_PORT from .env (that is where users change it); fall back to 8080.
# Reading $env:FRONTEND_PORT here would almost always be empty, which made the
# summary print 8080 even when .env said 18080 -- confusing during troubleshooting.
$port = "8080"
$envLine = Select-String -Path ".env" -Pattern '^FRONTEND_PORT=(.+)$' -ErrorAction SilentlyContinue | Select-Object -First 1
if ($envLine) {
    $candidate = $envLine.Matches[0].Groups[1].Value.Trim()
    if ($candidate) { $port = $candidate }
}
Write-Host ""
Write-Host "Started. Open:  http://localhost:$port" -ForegroundColor Green
Write-Host "Initial admin:  admin / admin123  (change it after first login)" -ForegroundColor Yellow
Write-Host ""
Write-Host "Useful commands:"
Write-Host "  logs : docker compose $(($files | ForEach-Object { '-f ' + $_ }) -join ' ') logs -f backend"
$stopSwitch = ""
if ($h2) { $stopSwitch += " -h2" }
if ($memory) { $stopSwitch += " -memory" }
Write-Host "  stop : .\scripts\docker-default.ps1$stopSwitch -Down"
Write-Host ""

if ($Logs) {
    & docker compose @composeFileArgs logs -f backend
}