# Wardriving — native mobile app (Kotlin Multiplatform)

Native client for Wardriving-over-Meshtastic: continuous coverage mapping while
the phone holds the radio link **and GPS in the background** — the one thing the
web PWA cannot do (Web Bluetooth drops GATT on tab-hide; Android Chrome kills
backgrounded tabs ~5 min).

Scope + decisions: the workspace scoping brief
`~/.hermes/profiles/unlazy-portfolio-manager/workspace/wardriving-native-app-scope.md`.
This README is the component-level map and the honest verification boundary.

## Layout

```
core/    Kotlin Multiplatform `core` — the decision engine + the SDK bridge.
         PURE, no platform bindings, JVM-unit-tested headlessly:
           SurveyEngine        active/passive survey mode + interval arm (port of app.js)
           SmartBackoff        progressive 20s→3600s ladder (port of app.js backoff)
           SmartPing.decide    the 7-branch ping decision (port of app.js smartPingDecision)
           ChannelUtilizationGate  pause/resume hysteresis, fail-open (port of app.js)
           GridMath/SmartCells latLonToCell + 3x3 context (port of app.js)
           bridge.MeshtasticBridge  thin adapter over meshtastic-sdk-core 0.2.0
android/  Android app module — SurveyForegroundService (connectedDevice|location FGS),
          MainActivity (permission-before-startForeground), AndroidManifest.
ios/      iOS app module — Info.plist background modes, BackgroundTracker.swift
          (CBCentralManager state restoration + CLLocationManager background).
```

## The key fact this app exists to provide

The web client (wardriving-server PWA) is the behavioural model — the native app
ports its exact survey/smart-backoff/decision logic into pure `core`, then wraps
it in OS background execution the browser cannot offer. `core` is transport-able
(Android/iOS/desktop all share it via Kotlin Multiplatform).

### GATE-A: we do NOT reinvent the wire protocol
`core/bridge` depends on the released **`org.meshtastic:sdk-core:0.2.0`** (Maven
Central). The SDK owns handshake, NodeDB, ACK correlation and channel decryption —
the wire details a web client had to hand-roll in `radio.js`. The bridge is just:
connect → (survey due?) → `sendText("0|lat|lon", channel=Wardriving)`.

## Verification

**Green now (headless, JVM):** `cd core && ../gradlew test` → **67 tests pass**,
including:
- backoff ladder 20/60/180/540/1620/3600s + cap; reset-on-move / reset-on-progress
  / preserve-on-background-resume (the user's 2026-10-06 semantic)
- every branch of `SmartPing.decide` (fixed, utilization, session-start,
  fixed-nodata, floor, refresh, covered, discovery, unknown) — expected values
  mirrored from wardriving-server `tests/test_smart_ping_decision.py`
- gate hysteresis [F,T,T,T,F], fail-open on never/stale
- grid math matches `coverage.latlon_to_cell(43.0,-78.8,300) = (-21361,15937)`
- `MeshtasticBridge.connect()` completes the **real SDK two-stage handshake**
  against the SDK's own `FakeRadioTransport(autoHandshake=true)` harness
- integration smoke: a due survey poll transmits `0|lat|lon` through the SDK
  (handle reaches `Sent`, payload decoded off the wire); passive mode sends nothing

**ABANDON (needs a real phone + radio — honest boundary, not buildable here):**
- background BLE link held off-screen ≥10 min (Android FGS + iOS bluetooth-central)
- background GPS continuous mapping while locked
- on-air survey ping → server `src=rf` ingest end-to-end from the native client

## On-device verification procedure (when a phone is attached)

For each OS, attach the Android (adb) or iPhone, then prove in this order:

1. **Permissions flow.** Launch → grant all → FGS starts (Android: `dumpsys
   activity services org.wardriving.android` shows the service running; the
   persistent notification is present).
2. **Radio connect.** Pair the Meshtastic node over BLE → bridge connects
   (log line `[ward] bridge connect ok`). Confirm the radio's channel decryption
   keyed on the Wardriving channel.
3. **Background link hold.** Home, screen off. Wait ≥10 min (Android) / monitor
   the blue background-location pill + Core Bluetooth events (iOS). The link must
   stay up — this is the PWA's documented fail case, now expected to pass.
4. **Background GPS.** While locked, confirm continuous position updates drive
   the grid (server logs show repeated `src=rf` pings from your node id).
5. **Loop self-termination.** In a green+fresh cell the ping ramp backs off to 0
   (covered); moving to an unknown cell resumes discovery. Watch `survey` state /
   server acked columns.

## Server leg
Reuses the existing wardriving-server REST/WS (`POST /api/…` + `:8001 /ws`). The
survey ping is ordinary RF text `0|lat|lon` → ingested as `src=rf`. No forged
counts: authenticity boundary of the web client is preserved by construction.

## Ledger
See [`GATES.md`](GATES.md) for the acceptance ledger and its explicit ABANDON lines.
## Shipping an update (in-app updater, v0.8.0+)

1. Bump **`versionCode`** (must increase — that is what drives the comparison) and
   `versionName` in `android/build.gradle.kts`.
2. From the server repo run `scripts/release_apk.sh "one-line release notes"`.
   It builds, copies the APK into the funnel and regenerates
   `static/client/version.json` with the APK's sha256, so the manifest can never
   describe a different file than the one being served.
3. Phones running an older `versionCode` get an **"Update available: vX — notes"**
   chip above the controls (and a "Check updates" button in Settings). Tapping it
   downloads the APK, verifies the sha256 while streaming, then opens the system
   installer — the app never installs silently.
4. `pytest tests/test_client_manifest.py` in the server repo guards the manifest.

Notes:
- **The signing key is pinned** to `keystore/pinned.jks` (gitignored, byte-identical
  to the debug key the phones already trust). Never change or regenerate it:
  sideload updates only install over the same signature, otherwise Android fails
  with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` and the app must be uninstalled.
- The manifest is served with `Cache-Control: no-store`; a cached manifest would
  pin phones to an old build.
- Install-from-unknown-sources must be granted once per phone (the app deep-links
  straight to that toggle).
- **Shizuku (recommended for devices that block sideloads)**: when the Shizuku
  service is running and this app has been granted access, the update button
  installs at shell privilege (`pm install` from `/data/local/tmp`) — one tap, no
  installer UI, and the OEM "package appears to be invalid" gate never applies.
  Without Shizuku the app falls back to the system installer, then to the browser.
  Shizuku's service stops on reboot: restart it with
  `adb shell <shizuku lib path>` or via its Wireless-debugging option.
  Note the Shizuku client API is pinned to `12.2.0`, the last release that exposes
  `newProcess` publicly (13.x made it private); it is protocol-compatible with a
  13.x server.
- **OEM fallback**: some devices (observed on this Motorola/MTK build) refuse both a
  `content://` handoff and a `PackageInstaller` session for a self-update — the
  installer aborts instantly with "App not installed" while the same APK installs
  over adb. The update button therefore tries the session first, then falls back to
  opening the APK URL in the browser (download -> install prompt). Users on those
  devices see 2 extra taps; nothing breaks.

## License

GPL-3.0-or-later. See [LICENSE](./LICENSE) and
[THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md).

**Source offer (GPLv3 §6).** Wardriving is free software licensed
GPL-3.0-or-later. The complete corresponding source for every build we
distribute — including all dependencies and modifications, notably the
patched Meshtastic Kotlin SDK (bundled under `meshtastic-sdk-fork/` in the
source release) — is available at no charge to anyone, in this repository
and in the companion repositories linked at the project's open-source
page, **https://buffalora.org/opensource/**. This paragraph is the written
offer accompanying those distributions. For an iOS binary,
the corresponding source is the full repository: the Swift app sources under
`ios/`, the shared Kotlin Multiplatform sources under `ios/shared/` (and
`core/`), the build scripts that assemble the app (Xcode project plus the
KMP/Gradle build inputs), and the exact toolchain versions used for the
build (Xcode/Swift and JDK/Kotlin versions recorded with the release). The
only material not offered is Apple signing keys and provisioning profiles,
which cannot be lawfully distributed; nothing else needed to rebuild and
re-sign the app is withheld.
