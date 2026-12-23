param(
    [Parameter(Mandatory=$true)]
    [string]$VersionLabel,

    [string]$Notes = "อัปเดตปรับปรุงการทำงาน",

    [int]$ApkVersionCode = 1,

    [string]$ApkVersionName = "1.0.0",

    [string]$ApkUrl = "https://github.com/peerapoltakawee-dev/drone-spray-calc/releases/download/v1.0.0/DroneSprayCalc-v1.0.0.apk"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$srcHtml = Join-Path $root "app\src\main\assets\index.html"
$otaDir = Join-Path $root "ota"
$dstHtml = Join-Path $otaDir "index.html"
$manifestPath = Join-Path $otaDir "version.json"

New-Item -ItemType Directory -Force -Path $otaDir | Out-Null

$nextWebVer = 1
if (Test-Path $manifestPath) {
    $prev = Get-Content $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $nextWebVer = [int]$prev.webVersion + 1
}

# Normalize to LF bytes so local and GitHub raw SHA-256 always match identically
$bytes = [System.IO.File]::ReadAllBytes($srcHtml)
$text = [System.Text.Encoding]::UTF8.GetString($bytes).Replace("`r`n", "`n")
$lfBytes = [System.Text.Encoding]::UTF8.GetBytes($text)
[System.IO.File]::WriteAllBytes($srcHtml, $lfBytes)
[System.IO.File]::WriteAllBytes($dstHtml, $lfBytes)

$sha = (Get-FileHash -Path $dstHtml -Algorithm SHA256).Hash.ToLower()

$manifest = [ordered]@{
    webVersion     = $nextWebVer
    versionLabel   = $VersionLabel
    sha256         = $sha
    indexUrl       = "https://raw.githubusercontent.com/peerapoltakawee-dev/drone-spray-calc/main/ota/index.html"
    notes          = $Notes
    apkVersionCode = $ApkVersionCode
    apkVersionName = $ApkVersionName
    apkUrl         = $ApkUrl
    updatedAt      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
}

$json = ($manifest | ConvertTo-Json -Depth 4) + "`n"
$jsonBytes = [System.Text.Encoding]::UTF8.GetBytes($json.Replace("`r`n", "`n"))
[System.IO.File]::WriteAllBytes($manifestPath, $jsonBytes)

git add ota/version.json ota/index.html app/src/main/assets/index.html
git commit -m "OTA v$VersionLabel (webVersion $nextWebVer): $Notes"
git push origin main

Write-Output "Published OTA v$VersionLabel (webVersion=$nextWebVer, sha256=$sha)"
