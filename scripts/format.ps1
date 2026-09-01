# ============================================================
# One-click code formatting script (Windows PowerShell)
# Usage:
#   .\scripts\format.ps1          format the whole frontend
#   .\scripts\format.ps1 check    check only, do not modify files
#
# If blocked by execution policy, run:
#   powershell -ExecutionPolicy Bypass -File scripts\format.ps1
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads
# BOM-less UTF-8 files as ANSI, which corrupts non-ASCII text.
# ============================================================

# cd to the frontend code directory (sibling of the scripts directory)
Set-Location -Path (Join-Path $PSScriptRoot "..\code")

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

if (-not (Test-Path "node_modules")) {
    Write-Host "node_modules not found, running npm install first..."
    Invoke-Tool npm @("install")
}

# ---------- ESLint (rules + Prettier integration) ----------
Step "Lint (eslint --fix)"
if ($Mode -eq "check") {
    Invoke-Tool npx @("eslint", ".", "--ext", ".vue,.js,.jsx,.cjs")
}
else {
    Invoke-Tool npm @("run", "lint")
}

# ---------- Prettier (source formatting) ----------
Step "Format (prettier)"
if ($Mode -eq "check") {
    Invoke-Tool npx @("prettier", "--check", "src/")
}
else {
    Invoke-Tool npm @("run", "format")
}

Write-Host ""
if ($Failed) {
    Write-Host "Finished with failures. Check the output above."
    exit 1
}
Write-Host "All formatting steps completed."
