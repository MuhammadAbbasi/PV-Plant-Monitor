# Gradle cannot run from a network drive: mirror the project to local disk and build there.
# Usage: ./build-local.ps1 :app:assembleDebug
$dest = "$env:LOCALAPPDATA\pv-monitor-build"
robocopy "$PSScriptRoot" "$dest" /MIR /XD build .gradle .kotlin /XF local.properties /NFL /NDL /NJH /NJS /NP
if ($LASTEXITCODE -ge 8) { exit $LASTEXITCODE }
$sdk = "$env:LOCALAPPDATA\Android\Sdk" -replace '\\', '/'
Set-Content -Path "$dest\local.properties" -Value "sdk.dir=$sdk" -Encoding ascii
Push-Location $dest
& "$dest\gradlew.bat" @args
$code = $LASTEXITCODE
Pop-Location
exit $code
