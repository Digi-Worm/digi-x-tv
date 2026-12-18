# Digi X TV

A native Android TV streaming client. Compose for TV UI, Media3/ExoPlayer
playback, embedded libtorrent for `infoHash` streams, local persistence.
**No login, no account, no server.**

**Developed by Digi**

---

## What it does

Digi X TV is a self-contained player for open addon-protocol catalogs. It talks
directly to addon HTTP endpoints and renders the results in a leanback UI:

```
GET  {addon}/manifest.json
GET  {addon}/catalog/{type}/{id}/{extra}.json   -> { "metas": [...] }
GET  {addon}/meta/{type}/{id}.json              -> { "meta": {...} }
GET  {addon}/stream/{type}/{id}.json            -> { "streams": [...] }
GET  {addon}/subtitles/{type}/{id}.json         -> { "subtitles": [...] }
```

**v2.1.0 features:**
- Native Android TV UI with Jetpack Compose for TV
- Built-in libtorrent engine for `infoHash` streaming
- Full LAN casting (active subnet scan + Cast setup scan + mDNS/NSD + HTTP endpoints)
- Phone/tablet compatibility (auto-rotates)
- Compact two-row player deck (~15% of frame)

`extra` is a URL-encoded path segment, not a query string: `search=foo&skip=10`.

Catalogs and metadata come from whatever addons the user installs. Streams are
either direct HTTP URLs or `infoHash` torrents, which are resolved locally by an
embedded BitTorrent engine and served to the player over a local HTTP range
server. Nothing is proxied through a remote service.

---

## Architecture

| Layer | File | Responsibility |
|---|---|---|
| Entry | `MainActivity.kt` | Deep links (`digix://detail/...`, `digix://stream/...`) |
| App | `DigiXApp.kt` | Process-wide singletons, storage sweep scheduling |
| Protocol | `data/AddonProtocol.kt` | Manifest/meta/stream models, stream scoring |
| Transport | `data/AddonClient.kt` | Addon HTTP calls, manifest resolution |
| Torrents | `data/TorrentEngine.kt` | libtorrent session, local range server |
| Storage | `data/StorageJanitor.kt` | Cache and payload sweeping |
| State | `ui/MainViewModel.kt` | Catalog, detail, stream and playback state |
| Player | `ui/player/PlayerScreen.kt` | ExoPlayer surface, controls, failover |

---

## Playback design notes

Three behaviours matter more than they look:

**1. Never trust a pre-allocated file.**
Torrent clients can pre-allocate the full file size as sparse zeros. If a
payload is trusted without verification, the player receives hundreds of
megabytes of `0x00`, fails with `UnrecognizedInputFormatException`, retries
another source, and loops forever. This build probes the file's leading bytes
for a real container magic number, forces a recheck when they are zero, and the
range server refuses to serve an all-zero head.

**2. Audio selection is track-first and language-strict.**
The audio panel combines source-level language chips (which pick the best source
that genuinely advertises that language, ranked for the measured connection)
with the actual embedded tracks of the file. Choosing a language first tries the
matching embedded track in the current container; if the file has several
tracks and none match, the player moves to the next source that advertises the
language instead of staying on the wrong track. A selected embedded track is
never reverted by the auto-selection ticker. Unknown/untagged single-track files
are accepted as advertised; missing "English" audio is no longer invented for
releases that carry no language tag.

**3. Quality follows the measured internet speed.**
`NetworkMonitor` runs a small Cloudflare throughput probe at launch and every
10 minutes, and also reads Android's link-bandwidth estimate as a conservative
fallback. Stream scoring penalises sources whose estimated bitrate does not fit
~72% of the measured download speed, so a 10 Mbps line starts on 1080p/720p
instead of buffering a 4K remux. The Quality panel shows the selected bitrate
and measured speed. Failover keeps the selected audio language, honours a hard
per-session switch budget, and no longer prefers a "warm" torrent that already
failed or that the viewer did not choose.

**4. Park, don't pause.**
A paused torrent can be resumed by the engine's own auto-management, silently
halving the bandwidth available to the stream the user is actually watching.
Parking clears the auto-managed flag before pausing, so an abandoned source
stays abandoned. Verified: a parked payload directory stayed frozen at 4636 KiB
across 45 s with zero growth.

**5. Protect the live payload.**
The storage sweeper must never delete the file currently being streamed. The
janitor takes an explicit pin on the active payload directory and skips it.

Stream selection ranks 10-bit HEVC last: on some TV decoders it produces no
frames at all. All failover paths share one ordering function so a retry cannot
land on a source the first pass already rejected.

**Dashboard freshness.** `New Releases`, `New Series` and date-sorted
`Recently Added Movies/Series` sit above the fold. Every background cycle now
refreshes *all* shelves (language, genre, year and addon rows), not only the
top four; returning to Home, exiting playback or resuming the app triggers a
throttled refresh. Year rails are derived from the current date.

---

## Building

Requires JDK 17 and Android SDK platform 34+.

```
.\gradlew.bat :app:assembleDebug      # local testing
.\gradlew.bat :app:assembleRelease    # signed release for updates
```

Outputs: `app/build/outputs/apk/debug/app-debug.apk` and
`app/build/outputs/apk/release/app-release.apk`. Release builds use the
untracked `keystore.properties`; see [SETUP.md](SETUP.md).

PowerShell prints a misleading `Exit code: 1` even on success. Trust the
`BUILD SUCCESSFUL` line.

---

## Automatic updates

Build 29 and later read `version.json` from the **digi-x-tv** repo once per day
on launch (via the GitHub contents API — `raw.githubusercontent.com` caches for
minutes and ignores query-string cache busting) and compare `versionCode` with
the version actually installed, read from `PackageManager`. When a newer version
exists the app posts a notification with a **Download** action.

There is also a **manual path**: *Settings → Check for updates*. It states the
current status ("You are on the latest version", "Version X is available") and
the button switches between **Check now** and **Update now**, which opens
`DownloadUpdateActivity` and hands the APK to the system installer.

The manual button always bypasses the once-a-day gate, so a freshly pushed
`version.json` is visible on the next tap. Notifications additionally require the
Android 13+ `POST_NOTIFICATIONS` runtime grant, which the app requests on first
launch; if it is denied, the Settings row is still authoritative.

**The repository must be public**, or the app gets 404 and never sees an update.

To publish an update (from build 29 onward):

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`, build the
   signed release APK.
2. Create a GitHub release tagged `v<versionName>-b<versionCode>` and attach the
   APK asset (e.g. `DigiX-TV-v2.4.2-b34.apk`).
3. Edit `version.json` at the repo root so `versionCode`, `versionName`,
   `apkUrl` and `notes` match, and push it to `main`.
4. Installed builds see it on the next launch or manual check; tapping Update
   downloads, verifies the versionCode and hands it to the installer. Same
   signing key means it updates in place without uninstalling.

Android forbids silent self-updates, so the final step is always the system's own
"update this app?" prompt. The APK must also be signed with the same key as the
installed build, and users must allow "install unknown apps" for Digi X TV.

**Bridge release / migration (build 29+).** Build 28 and earlier still read
`update.json` from `xflix-tv/main`, so build 29 is announced there once. Build 29
was the last build on that channel; from build 29 onward the app reads
`digi-x-tv/main/version.json`. Build 28 was debug-signed with an old key and
build 29+ use the stable release key, so existing build 28 devices must uninstall
once and install the current release. Once on build 29 or newer, every later
update (builds 30/31 cast fixes, build 32 phone-served casting, build 33
background-cast fixes, build 34 slow-start timeout) installs in place automatically.

### Why an update could "do nothing"

`DownloadManager` never overwrites an existing destination — it saves alongside it
as `name-1.apk`, `name-2.apk`, and so on. The old code always installed the
hard-coded `DigiX-TV-update.apk`, so a second update reinstalled the *first*
download and the app stayed on the old build no matter how many times you tapped.

`DownloadUpdateActivity` now:

- names each download `DigiX-TV-update-<versionCode>.apk`, so builds cannot collide;
- deletes leftover `DigiX-TV-update*.apk` files before downloading;
- installs the file path returned by `DownloadManager` (`COLUMN_LOCAL_URI`) instead
  of assuming a name;
- reads the downloaded APK with `getPackageArchiveInfo` and refuses to install it
  unless its `versionCode` matches the one advertised in `version.json` (build 29+), deleting
  the file and reporting "Downloaded build N instead of M" if it does not.

That last check turns a silent no-op into a visible error, which is what would
have caught the original bug instead of leaving you on the old version.

`StorageJanitor` also removes `DigiX-TV-update*.apk` files older than ten minutes
from the app's Downloads folder on every start and in the periodic sweep. Older
builds left one ~46 MB installer per update — six of them on the dev TV — and the
oldest was a build several versions behind, which is what the installer picked up
and why Android reported a downgrade as an invalid package.

### What casting does and does not do

Two protocols are supported, and the picker marks which one each device uses.

**Discovery does not depend on mDNS.** This is the fix for "the phone can't see
any TV". mDNS is the documented mechanism, but it is also the least reliable
part of Android networking: many access points filter multicast, some Wi-Fi
drivers disable it in power save, and `NsdManager` is missing or broken on a
fair number of phones. Discovery therefore runs three probes concurrently:

| Path | Port | Endpoint | Catches |
|---|---|---|---|
| Digi X TV scan | 47823 | `GET /health` | our own receiver, by address |
| Cast setup scan | 8008 | `GET /setup/eureka_info` | every Chromecast / Cast TV, by address |
| mDNS / NSD | — | `_digixtv._tcp.`, `_googlecast._tcp.` | cross-subnet, and device display names |

The two address scans are what make it behave like any other casting app: they
need no multicast at all, so a phone whose mDNS is dead still sees the TV. The
Cast probe gets its own 1.2 s budget rather than the 400 ms used for `/health`,
because a Cast receiver's embedded web server answers slower and the tighter
window was making real TVs intermittently absent.

**Digi X TV** (`_digixtv._tcp.`, port 47823) — the phone sends a stream
*descriptor*; the TV resolves it itself through its own torrent engine, so
playback continues after the phone leaves the room or locks. On a TV the
receiver is kept alive by a foreground service (`CastReceiverService`), so the
TV stays discoverable while on the home screen or in another app. If Android
blocks the background launch of the player, an incoming-cast notification is
posted and the cast starts when the notification is tapped or the app is opened.
The TV's own receiver is excluded from the phone's picker, Digi X TV targets are
listed before Chromecast targets, and picking the Chromecast row of a TV that
also runs Digi X TV for a torrent/MKV source automatically routes to the Digi
X TV receiver on the same address.

**Runtime permissions are required on modern Android.** Android 13+ needs
`NEARBY_WIFI_DEVICES` and Android 17+ needs `ACCESS_LOCAL_NETWORK` for LAN
discovery and connections. The phone asks for them when Cast is tapped; without
them the picker sat on "Scanning…" forever with no error.

**Chromecast / Google Cast** (`_googlecast._tcp.`, port 8009) — implemented
natively in `ChromecastClient`, with no Play Services dependency and no
registered receiver app ID. It speaks Cast v2 over TLS: a 4-byte length-prefixed
`CastMessage` protobuf, `LAUNCH` of Google's Default Media Receiver (`CC1AD845`),
then `LOAD` on the returned `transportId`. Verified against real hardware.

A Chromecast is a *dumb player*: it fetches the media URL itself. Modern Cast
receivers (Chromecast with Google TV / TCL Mediashell) also decode Matroska, so
MP4/WebM/MKV/HLS/DASH URLs are sent directly. If the receiver refuses one, the
error suggests the Digi X TV row or a different source instead of leaving a
black screen.

**Casting without Digi X TV installed on the TV.** A Chromecast-only TV still
works: for a torrent, the phone runs the torrent in its own `TorrentEngine`,
serves it over LAN on the range server (`http://<phone-ip>:<port>/<fileIdx>`),
and sends that URL to the Chromecast. The phone holds a partial wake lock and
must stay on the same Wi-Fi while you watch. If the TV also exposes a Digi X TV
receiver whose Activity is on screen, the same Chromecast row auto-routes to
that receiver so playback survives the phone leaving. A TV with neither Digi X
TV nor Chromecast/Google Cast (e.g. only AirPlay/Miracast) cannot be driven from
this app.

**Background casts and the "timer plays but no video" bug.** A TV-side receiver
can keep running while its Activity is not on screen, but Android blocks a
foreground service from bringing that Activity forward (verified in logcat:
`Background activity launch blocked`). Playback used to start anyway: audio and
the timer advanced in the background while the viewer saw the launcher or the
TV's Cast screen, with no picture. Build 33 fixes this three ways:

1. `/health` now reports `appForeground`. If the viewer picks a Digi X TV target
   whose app is in the background and that TV also exposes Chromecast, the phone
   automatically routes to the Chromecast (phone-served) so the picture appears
   without opening the TV app.
2. If there is no Chromecast fallback, the pending cast is held in
   `CastReceiverHub` and playback only starts once the TV Activity is RESUMED;
   the incoming-cast notification opens the app with the video visible.
3. `PlayerScreen` pauses when its Activity leaves the foreground and resumes on
   return, and a stream prepared while backgrounded waits for ON_RESUME. No more
   invisible audio/timer in the launcher.

**Black openings and slow phone-served starts.** Two things made the Chromecast
path look broken on a TCL even after the above: some releases open with a black
picture (only audio/timer) for the first ~10–15 s, and a large phone-served MKV
can take 20–35 s to reach the TV's Cast player. The app used to declare failure
after 10 s, close the session and show "couldn't play" while the TV was still
buffering. Build 34 waits up to 45 s for the receiver's verdict; the cast sheet
now says to let a large/black opening settle before pausing. Verified with the
Spider-Man: Brand New Day release: its first 10 s decode black, the picture
appears by 15–20 s, and the TV renders it from both a host range server and the
phone's torrent server.

`play()` waits for the receiver's verdict and treats `LOAD_FAILED` or an `IDLE`
state with an `idleReason` as failure. A well-formed `LOAD` is always *accepted*
by the device before it discovers it cannot play the media, so returning on send
would have reported broken casts as successful.

**AirPlay is not supported.** There is no public sender protocol or SDK.

### Why the Play button did nothing on a phone

Two independent faults stacked up, and either one alone produced the same
symptom.

**Wrong button type.** Play, "More Info" and "My List" were
`androidx.tv.material3.Button`, and the stream rows were `androidx.tv.material3.Card`.
Those components activate from a D-pad `KEYCODE_DPAD_CENTER` key event; they have
no `clickable` touch handling of their own. On a phone the button rendered
correctly and highlighted on press, but the tap went nowhere. They now all use
`ActionPill` (a `Box` with `clickable`), which handles touch *and* still responds
to the D-pad centre key when focused, so TV behaviour is preserved rather than
traded away.

**Clipped hit box.** The hero was `Box(height = backdropHeight)` inside a
`LazyColumn` item. Inside a lazy item the incoming max height is infinite, so
`maxHeight * 0.5f` was `Infinity` and `coerceIn` pinned it to the 420dp ceiling
on every device. The title, wrapped chips, four-line synopsis and the action row
are taller than that in portrait, and the row is `align(BottomStart)`, so it grew
*upward out of* the Box. A parent does not hit-test children drawn outside its
bounds — the button was visible and unclickable. The hero now uses
`heightIn(min = …)`, sized from the configuration's screen height instead of the
infinite parent, so it grows to fit its content.

---

## Layout reference

The UI was measured against a leanback reference build for spacing and palette
only — no code was reused:

| Measured | Used here |
|---|---|
| side rail width | 85dp |
| poster card | 125dp, 10dp gaps |
| background / surface | `#0C0C10` / `#18181C` |
| accent | `#E50914` |

Everything is sized from the viewport rather than fixed dp, because TV panels
vary widely in reported density.

---

## Requirements

- Android TV / Google TV / Phones / Tablets, API 24+
- `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`
- No Google account, no network login
- WiFi connection required for casting
- Phone and TV must be on the same network. The phone finds TVs three ways at
  once: a direct scan of the local /24 on the cast port (`GET /health`, results
  in ~2 s), a direct scan of the same /24 on **port 8008** (`GET
  /setup/eureka_info`, which every Google Cast device serves), and mDNS/NSD,
  which also covers the case where the TV sits on a different subnet and the
  router lets multicast through. Manual address entry remains the fallback for
  isolated guest networks, and now recognises both Digi X TVs and Cast devices.
