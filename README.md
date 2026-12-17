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

## Updates

Builds from v2.2.0 onward check the repo's `version.json` (with GitHub Releases
as a fallback) at launch and in **Settings → App Updates**, then download the
release APK and hand it to Android's package installer. The release key lives in
the untracked `keystore.properties`/`keys/digix-release.keystore`; keep it, or
future updates will not be installable over the current build. Builds signed
with a different key (including the old 2.1.0 debug APK) need a one-time
uninstall; the updater detects the mismatch and points at the release page.

## Requirements

- Android TV / Google TV, API 24+
- `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`
- No Google account, no network login
