# ============================================================
# One-click code formatting script (Windows PowerShell)
# Usage:
#   .\scripts\format.ps1          format all sub-projects
#   .\scripts\format.ps1 check    check only, do not modify files
#
# Covers three sub-projects:
#   backend  - Java (Spotless / palantir-java-format)
#   frontend - user-facing Vue app (ESLint + Prettier)
#   admin    - admin console Vue app (ESLint + Prettier)
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\format.ps1
#
# cd to repo root (parent of the scripts directory)
$script:RepoRoot = (Resolve-Path -Path (Join-Path $PSScriptRoot "..")).Path
Set-Location -Path $script:RepoRoot
# ============================================================

# cd to repo root (parent of the scripts directory)
Set-Location -Path (Join-Path $PSScriptRoot "..")

$Mode = "apply"
if ($args.Count -ge 1 -and $args[0] -eq "check") {
    $Mode = "check"
}

$Failed = $false

function Step([string]$Message) {
    Write-Host ""
    Write-Host "==> $Message"
}

function Invoke-Tool {
    param($Command, [string[]]$Arguments)
    & $Command @Arguments
    if ($LASTEXITCODE -ne 0) {
        $script:Failed = $true
    }
}

# ---------- 1. Java: backend ----------
Step "[1/3] Java (backend)"
Set-Location backend

if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) {
    Write-Host "mvn not found. Please install Maven first."
    $Failed = $true
}
elseif ($Mode -eq "check") {
    Invoke-Tool mvn @("spotless:check")
}
else {
    Invoke-Tool mvn @("spotless:apply")
}
Set-Location $script:RepoRoot

# ---------- 2/3 and 3/3. Vue projects (frontend and admin) ----------
# ---------- 2/3 and 3/3. Vue projects (frontend and admin) ----------
#
# Both are independent Vite projects with their own package.json and
# node_modules, and both use ESLint + Prettier. They are handled by the
# same function so the two can never drift apart in how they are checked.
function Format-VueProject {
    param([string]$Dir, [string]$Label, [string]$StepLabel)

    Step "$StepLabel $Label"

    if (-not (Test-Path $Dir)) {
        Write-Host "$Dir not found, skipped."
        return
    }

    # Always start from the repo root, and always come back to it.
    # Using a relative "Set-Location ../.." here is wrong: after entering
    # "frontend" the parent chain leads outside the repo, so the second
    # project would be looked up in the wrong directory (and skipped).
    Set-Location (Join-Path $script:RepoRoot $Dir)

    if (-not (Test-Path "node_modules")) {
        Write-Host "node_modules not found, running npm install first..."
        Invoke-Tool npm @("install")
    }

    if ($Mode -eq "check") {
        # lint without --fix: only report, never modify files in check mode
        Invoke-Tool npx @("eslint", ".", "--ext", ".vue,.js")
        Invoke-Tool npx @("prettier", "--check", "src/")
    }
    else {
        Invoke-Tool npm @("run", "lint")
        Invoke-Tool npm @("run", "format")
    }

    Set-Location $script:RepoRoot
}

Format-VueProject -Dir "frontend" -Label "(frontend)" -StepLabel "[2/3] Frontend"
Format-VueProject -Dir "admin" -Label "(admin)" -StepLabel "[3/3] Frontend"

Write-Host ""
if ($Failed) {
    Write-Host "Finished with failures. Check the output above."
    exit 1
}
Write-Host "All formatting steps completed."