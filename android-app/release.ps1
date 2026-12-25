# Build the signed release and publish it for the phones: the server offers the newest file in
# android-app\release to every installed app (in-app update) and to Telegram /apk.
# Before running: raise versionCode (and versionName) in app\build.gradle.kts.
# Usage: .\release.ps1
$ErrorActionPreference = "Stop"
$secrets = "C:\secrets\pv-monitor"
$gradle = Get-Content "$PSScriptRoot\app\build.gradle.kts" -Raw
$code = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
$name = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if (-not $code -or -not $name) { throw "versionCode / versionName not found in app\build.gradle.kts" }

$target = "$PSScriptRoot\release\PV-Monitor-$name-$code.apk"
if (Get-ChildItem "$PSScriptRoot\release" -Filter "*-$code.apk" -ErrorAction SilentlyContinue) {
    throw "Version code $code is already published. Raise versionCode in app\build.gradle.kts first."
}

$pass = (Get-Content "$secrets\pv-monitor-release-passwords.txt" | Where-Object { $_ -like "GET_KS_PASS=*" }) -replace '^GET_KS_PASS=', ''
$env:GET_KS_PATH = "$secrets\pv-monitor-release.jks"
$env:GET_KEY_ALIAS = "getmonitor"
$env:GET_KS_PASS = $pass
$env:GET_KEY_PASS = $pass

& "$PSScriptRoot\build-local.ps1" :app:testDebugUnitTest :app:assembleRelease
if ($LASTEXITCODE -ne 0) { throw "Build failed" }

New-Item -ItemType Directory -Force "$PSScriptRoot\release" | Out-Null
Copy-Item "$env:LOCALAPPDATA\pv-monitor-build\app\build\outputs\apk\release\app-release.apk" $target
Copy-Item $target "$secrets\"
Write-Host "Published $target - phones will offer the update the next time the app is opened."
