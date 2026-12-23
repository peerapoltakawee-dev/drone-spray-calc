param(
    [Parameter(Mandatory=$true)]
    [string]$VersionLabel,

    [string]$Notes = "อัปเดตปรับปรุงการทำงาน",

    [int]$ApkVersionCode = 1,

    [string]$ApkVersionName = "1.0.0",

    [string]$ApkUrl = ""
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

Copy-Item -Force $srcHtml $dstHtml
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

$json = $manifest | ConvertTo-Json -Depth 4
[System.IO.File]::WriteAllText($manifestPath, $json, [System.Text.UTF8Encoding]::new($false))

git add ota/version.json ota/index.html app/
git commit -m "OTA v$VersionLabel (webVersion $nextWebVer): $Notes"
git push origin main

Write-Output "Published OTA v$VersionLabel (webVersion=$nextWebVer, sha256=$sha)"
