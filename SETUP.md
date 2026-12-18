# Working on Digi X TV from a fresh clone

This is the loop to use every session: pull, build, test on the TV, archive the
APK, push. Nothing here needs the old local machine state.

Repository: `https://github.com/Digi-Worm/xflix-tv.git` (public)

---

## 1. Prerequisites

| Tool | Version | Notes |
|---|---|---|
| JDK | 17 | `JAVA_HOME` must point at it |
| Android SDK | platform 34, build-tools 34.0.0 | `ANDROID_HOME` set |
| Git | any recent | |

Gradle is **not** installed globally. The wrapper (`gradlew.bat`) pins the correct
version and downloads it on first run.

`local.properties` is intentionally not in the repo (it holds a machine-specific
SDK path). Create it once per machine:

```
sdk.dir=C\:\\Android\\Sdk
```

Or just set `ANDROID_HOME=C:\Android\Sdk` and skip the file.

---

## 2. Clone and build

```
git clone https://github.com/Digi-Worm/digi-x-tv.git
cd digi-x-tv
.\gradlew.bat :app:assembleDebug --offline
```

- Output: `app/build/outputs/apk/debug/app-debug.apk`
- PowerShell prints a misleading `Exit code: 1` even on success. Trust the
  `BUILD SUCCESSFUL` line, not the exit code.
- `--offline` works after the first build has populated the Gradle cache.
  Drop it on a fresh machine so dependencies can download.

### Release signing (required for in-app updates)

The app's update channel downloads a release APK and hands it to Android's
installer. Android only replaces an installed app with an APK signed by the
**same key**, so published builds must use one stable release key.

1. Create or restore `keystore.properties` at the repo root (gitignored):

   ```
   storeFile=C:\keys\digix-release.keystore
   storePassword=<password>
   keyAlias=digix
   keyPassword=<password>
   ```

2. Keep the `.keystore` and `keystore.properties` somewhere safe (password
   manager / private backup). They are never committed. Future releases must be
   signed with the same key or the in-app updater will refuse to install them.
3. Build the signed release APK:

   ```
   .\gradlew.bat :app:assembleRelease --offline
   ```

   Output: `app/build/outputs/apk/release/app-release.apk`.
   Without `keystore.properties` the release build falls back to the local debug
   key (fine for testing, not for publishing).

> **One-time migration (build 28 → current):** all deployed devices up to build
> 28 were signed with the old Windows Android debug key. Build 29+ uses the
> stable release key above, so Android cannot install it over build 28. Build 29
> is announced through the old `xflix-tv/main/update.json` channel one last time;
> uninstall the old app once, install the current release (build 30), and every
> later update is delivered automatically from `digi-x-tv/main/version.json`
> without uninstalling. Build 29 installs update in place to build 30.

---

## 3. Install on the TV

The TV is reached over ADB on the LAN (port 5555 is enabled in TV developer
options).

```
adb connect 192.168.1.111:5555
:: release build (signed; this is what gets published)
adb -s 192.168.1.111:5555 install -r app\build\outputs\apk\release\app-release.apk
:: or the debug build for local testing
adb -s 192.168.1.111:5555 install -r app\build\outputs\apk\debug\app-debug.apk
adb -s 192.168.1.111:5555 shell am start -n dev.digi.digix/.MainActivity
```

If the installed build was signed with a different key (build 28 and older),
`install -r` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. That is expected
once; uninstall first (`adb uninstall dev.digi.digix`), then install the new
release. Every later update signed with the same release key installs in place.

Package id: `dev.digi.digix`

### TV specifics that cost time if forgotten

- **Always pass `-s 192.168.1.111:5555`.** An emulator is often also attached
  (`emulator-5554`) and will silently receive the command otherwise.
- The TV is a 3840x2160 panel overridden to 1920x1080 at `density 320`, so the
  Compose viewport is only **960x540 dp**. Size layouts from the viewport, never
  from fixed dp, or everything renders double size.
- **`adb screencap` returns black** on this TV. To inspect UI, dump the view
  tree instead and read it as UTF-8:
  ```
  adb -s 192.168.1.111:5555 shell uiautomator dump /sdcard/x.xml
  adb -s 192.168.1.111:5555 pull /sdcard/x.xml .
  ```
- `uiautomator dump` fails with "null root node" while the player surface is
  playing with the overlay hidden, and intermittently right after launch. Press
  OK first, or retry after 10-15 s.
- **Do not run `wm size 1280x720`.** Android TV rejects it with a "does not
  support display resolution" system dialog. Reset with `wm size reset`.
- A preinstalled vendor streaming app can steal the foreground and invalidate
  measurements. Force-stop it before testing.
- TCL's own player (`com.tcl.tv`) can also take over when OK is pressed inside
  a playing stream.
- D-pad keyevents are flaky. Prefer `input tap x y` using coordinates taken from
  a `uiautomator` bounds dump. Tapping the *text* node of a Play button often
  does nothing - tap the clickable parent's bounds, or focus it and send
  `keyevent 23`.
- Text glyphs such as `▶`, `⌕`, `×`, `·` render as `?` on this panel. Use
  vector icons from `material-icons-extended` or plain words.

---

## 4. Archive and publish the tested build

Only publish a build you have actually verified. Build the signed release APK
(`:app:assembleRelease`), then copy/rename it to
`backups\apk\DigiX-TV-v<versionName>-b<versionCode>.apk` and attach that exact
file to the GitHub release. `release/` and `backups/` are gitignored: binaries
belong to the GitHub release, not to the git history.

Publishing an in-app update is three steps:

1. Build the signed release APK and compute its SHA-256 + byte size.
2. Create a GitHub release tagged `v<versionName>-b<versionCode>` (e.g.
   `v2.3.2-b31`) with the asset `DigiX-TV-v2.3.2-b31.apk`.
3. Commit `version.json` at the repo root and push to `main`:

   ```json
   {
     "versionName": "2.3.2",
     "versionCode": 31,
     "apkUrl": "https://github.com/Digi-Worm/digi-x-tv/releases/download/v2.3.2-b31/DigiX-TV-v2.3.2-b31.apk",
     "sha256": "<64 hex chars>",
     "sizeBytes": 12345678,
     "notes": "Short user-facing release notes"
   }
   ```

Installed apps read `version.json` from `main` at launch and compare
`versionCode` with `BuildConfig.VERSION_CODE`; the GitHub Releases API is the
fallback. Never publish an APK signed with a different key.

**One-time bridge for build 28 devices:** build 29 is also uploaded to the old
`xflix-tv` repo (`release/DigiX-TV-v2.3.0-b29.apk`) and its `update.json` is set
to versionCode 29. Build 28 downloads it from there, then build 29 checks
`digi-x-tv` from then on. Future releases do not touch `xflix-tv`.

---

## 5. Bump the version

Edit `app/build.gradle.kts`:

```kotlin
versionCode = 32         // always +1
versionName = "2.3.3"    // semantic
```

`versionCode` must strictly increase or the TV will refuse the downgrade/upgrade
depending on direction. The current release is **2.3.2 / build 31**; update
`version.json` to match the new tag and APK in the same commit.

---

## 6. Push

```
git add -A
git commit -m "Digi X TV v2.3.2 (versionCode 31): <what changed>"
git push origin main
```

Practical commit-message rule: state the **user-visible symptom** that was fixed
and the **measurement** that proves it. Future debugging depends on those numbers
more than on the prose.

---

## What is in the repo and what is not

Tracked:

```
app/src/main/java/dev/digi/digix/**       Kotlin sources (player, cast, updater, data)
app/src/main/res/**                        icons, theme, strings, update_paths
app/src/test/**                            JVM tests for audio/network/date logic
app/src/main/AndroidManifest.xml
app/build.gradle.kts
build.gradle.kts, settings.gradle.kts, gradle.properties
gradle/wrapper/**                          wrapper jar + properties
gradlew.bat
backup-apk.ps1, serve-apk.js
version.json                               update manifest read by build 29+
README.md, SETUP.md, .gitignore
```

Not tracked, on purpose:

| Path | Why |
|---|---|
| `ref/` | official APK plus jadx/apktool output, ~1099 MB. Over GitHub's 100 MB per-file limit and not needed to build. Kept locally as UI reference. |
| `tools/` | jadx, apktool, libtorrent4j jars, ~256 MB. Same reason. |
| `backups/` | rolling local APK archive (4 newest). |
| `app/build/`, `.gradle/`, `.kotlin/` | regenerated by Gradle. |
| `local.properties` | machine-specific SDK path. |

Because `ref/` and `tools/` are ignored rather than deleted, builds still work
locally without them, and they remain available if UI measurements need to be
re-checked against the official build. They just never reach GitHub.
