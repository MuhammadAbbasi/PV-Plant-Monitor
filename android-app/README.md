# PV Monitor (Android)

Phone app for the monitoring server at `https://example.com`. It reads `/api/mobile/*`
from the dashboard and receives push notifications through Firebase Cloud Messaging.

## Build

Gradle cannot run from a network drive, so `build-local.ps1` mirrors this folder to
`%LOCALAPPDATA%\pv-monitor-build` and builds there. Needs JDK 21 and the Android SDK in
`%LOCALAPPDATA%\Android\Sdk`.

```powershell
.\build-local.ps1 :app:testDebugUnitTest      # unit tests
.\build-local.ps1 :app:assembleDebug          # debug APK
```

The APK is written under `%LOCALAPPDATA%\pv-monitor-build\app\build\outputs\apk\`.

### Release build

Set the four signing variables, then build:

```powershell
$env:GET_KS_PATH   = "C:\secrets\pv-monitor\pv-monitor-release.jks"
$env:GET_KEY_ALIAS = "getmonitor"
$env:GET_KS_PASS   = "<from pv-monitor-release-passwords.txt>"
$env:GET_KEY_PASS  = "<same file>"
.\build-local.ps1 :app:testDebugUnitTest :app:assembleRelease
```

Without `GET_KS_PATH` the release APK is built unsigned and phones will refuse it.

## Files that are not in the repository

| File | Where | What |
|---|---|---|
| `google-services.json` | `app/` (copy from `configuration/firebase/`) | Firebase app config, needed to build |
| `pv-monitor-release.jks` | `C:\secrets\pv-monitor\` | Release signing keystore |
| `pv-monitor-release-passwords.txt` | `C:\secrets\pv-monitor\` | Keystore alias and passwords |
| `pv-monitor-firebase-adminsdk-*.json` | `configuration/firebase/` on the server | Server key for sending pushes |

**Back up the keystore and its passwords.** If they are lost, an update can only be installed
after uninstalling the app from every phone. Never commit any of these files.

## Install on a phone

1. Copy `PV-Monitor-<version>.apk` to the phone (USB, Drive, chat).
2. Open it from the file manager and allow "install unknown apps" for that file manager when asked.
3. Sign in with the dashboard account and allow notifications.

Updates install over the old version as long as they are signed with the same keystore.

## New version

1. In `app/build.gradle.kts` raise `versionCode` by one (Android refuses an equal or lower number)
   and set `versionName`.
2. Run `.\release.ps1`.

Phones offer the update when the app is next opened (and on return to it, at most every 6 hours):
**Update**, then the system's confirm. The first time Android also asks to allow PV Monitor to
install apps. The first install on a phone is still by hand (Telegram `/apk` or the file).

## Testing without the real server

`tests/mobile/mock_server.py` (repository root) serves test data on a local port; login `demo` / `demo`.
Debug builds may talk to it from the emulator at `http://10.0.2.2:<port>` (set under *Advanced* on
the login screen). `MOCK_MODE` = `normal`, `stale`, `nodata`, `unknown_alerts` or `locked`.
Release builds accept HTTPS only.

## Server side

The server needs `pip install firebase-admin` and the admin key in `configuration/firebase/`;
without them the app works but no pushes are sent. After a deploy run
`python tests/mobile/smoke.py https://example.com` with `GET_USER` / `GET_PASS` set.
