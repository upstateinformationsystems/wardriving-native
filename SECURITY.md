# Security Policy & Review Log — wardriving-native (Android + iOS/KMP)

GPL-3.0-or-later. Companion to the server's `SECURITY.md` (same threat model
abbreviated below). Weekly reviews append a dated section.

## Threat model (client-relevant)

- Network attacker / drive-by hostile client: **out of client scope** — the
  server's own review (server repo `SECURITY.md`, 2026-11-13) covers it.
- Hostile radio node broadcasting spoofed MeshPackets over BLE: in scope —
  the radio link IS an attacker-facing interface; decoded frames are rendered
  and reported, never executed.
- Malicious APK installer / physical device access: **out of scope** by
  charter (user-approved installs; updates are hash-verified against the
  server's `version.json`).

## Review 2026-11-13 (baseline — automated review agent)

### Android (`android/src/main`)

| Area | State | Verdict |
|---|---|---|
| Backup leak | `android:allowBackup="false"` — survey DB + credentials never leave via adb backup | Clean |
| Cleartext | no `usesCleartextTraffic`, no `network_security_config` → cleartext is blocked at `targetSdk 37`; all traffic HTTPS (funnel) | Clean |
| Exported components | only `MainActivity` (launcher). `SurveyForegroundService` exported=false; `FileProvider` exported=false + `grantUriPermissions` (update APK shared only via content-URI grant to the installer); `InstallResultReceiver` exported=false | Clean |
| Install channel | `REQUEST_INSTALL_PACKAGES` by design; APK hash-verified against `version.json` before install (updater), system installer confirms | Accepted (documented) |
| BLE permissions | `BLUETOOTH_SCAN` carries `neverForLocation`; `ACCESS_FINE/COARSE_LOCATION` exist only as the pre-Android-12 (API 26–30, minSdk 26) BLE fallback where the platform requires them; `ACCESS_BACKGROUND_LOCATION` only for the declared `location` FGS type (the survey itself) | Clean — minimized for the API floor targeted |
| logcat | one INFO line logs the device's OWN last-known position at service seed; no other-user node IDs/positions are logged | Accepted (own-device, single line) |
| Secret storage | per-server credentials in plain `SharedPreferences` (app-private sandbox) | Accepted — see recommendations |

### iOS (`ios/`)

| Area | State | Verdict |
|---|---|---|
| ATS | `NSAllowsArbitraryLoads = true` — app-wide cleartext allowance. Rationale: the server URL is user-configurable (tailnet hosts and LAN `http://host:port` dev servers are legitimate targets), so scoping ATS to specific domains would break supported dev flows. | Accepted, **flagged broad** — narrowing to `NSExceptionDomains` (`*.tail*.ts.net`, localhost/LAN ranges) is the owner's call (behavior change), escalated 2026-11-13 |
| Secrets | server credentials in `UserDefaults` (`AppSettings.serverCredential`); sandboxed but visible to a jailbroken device or an unencrypted iOS backup; Keychain not used | Accepted — migration to Keychain recommended (escalated) |
| Position logging | no `print`/`NSLog`/`os_log` of coordinates or secrets | Clean |
| Grid cache | `GridDiskStore` in Application Support, excluded rationale documented (not UserDefaults) | Clean |

### Findings register

No code findings this review — every checked control passed or is an
accepted risk above. Both platform suites were green on this tree at
HEAD at the time of writing (license-sweep verification run, same commit:
`:core:test` + `:android:testDebugUnitTest` — 200 tests, 0 failures; KMP
iOS targets build only on the Mac, skipped-with-reason).

## Recommendations (owner's call; behavior changes, not silently applied)

1. **iOS ATS**: replace app-wide `NSAllowsArbitraryLoads` with
   `NSExceptionDomains` scoped to tailnet + private-range hosts.
2. **Secrets at rest**: Android `EncryptedSharedPreferences` / iOS Keychain
   for the per-server credential maps (defense-in-depth vs jailbreak/backup
   extraction; changes storage format → needs a migration).
3. Keep the logcat position line under review if more INFO logging is added.

## Review 2026-11-17 (weekly — automated review agent)

Scope: new code since baseline — the security wave `7b01681` (+gates/evidence
`4ca3085`, notices `ff2ee89`). Verdict: **the wave closes all three items the
2026-11-13 baseline escalated, cleanly**:

| Baseline item | Now | Review verdict |
|---|---|---|
| Android: credentials in plain SharedPreferences | `SecurePrefs` (EncryptedSharedPreferences, AES256-GCM master key, file `secure_prefs`); `SecretMigrator` moves `serversJson` out crash-safe (encrypted write is read-back-confirmed BEFORE the plaintext is deleted; a crash between the two self-heals via repair pass; encrypted store is authoritative — plaintext can never shadow it) | **Fixed.** `Settings` routes every cred read/write through the encrypted store; legacy `apiKey` scrubbed after migration. Pure-Kotlin seam → JVM-tested (`SecretMigratorTest`). |
| iOS: `NSAllowsArbitraryLoads=true` | `false` + `NSAllowsLocalNetworking` + exception domain `tail9b7a54.ts.net` (incl. subdomains) | **Fixed** as recommended. Gregory-approved behavior change: raw-LAN-IP `http://` server URLs now fail on iOS (ATS cannot exception raw IPs); sanctioned path is the tailnet host. |
| iOS: credentials in UserDefaults | `SecureStore` — one `kSecClassGenericPassword` item per server URL, `kSecAttrAccessibleAfterFirstUnlock` (background survey wakes must read creds); plaintext map removed only when ALL writes succeed; legacy single-secret fields cleared after move | **Fixed**, with one accepted fallback below. |

Wave-specific checks: no secret/coordinate values reach any log statement on
either platform (grep sweep: the only NSLog sites print Keychain *status
codes*, never payloads; SecretMigrator never logs the blob). Migration
idempotence is enforced by construction (encrypted-present ⇒ repair-and-noop).

### Accepted risks (new in this review)

- **iOS Keychain-unavailable fallback**: if a Keychain write fails, that device
  keeps the old plaintext-UserDefaults behavior by design ("never brick
  pairing"). Deliberate availability trade; fallback events are greppable via
  the `securestore: fallback` marker in os_log.
- **`androidx.security:security-crypto:1.1.0-alpha06`** is an alpha dependency
  (Apache-2.0, notices updated). Watch for the stable release.

### Register status

Baseline recommendations 1 and 2: **landed** (7b01681). Recommendation 3
(logcat INFO line): unchanged, still one own-device line, still accepted.

### Verification

`:core:test` + `:android:testDebugUnitTest` at `ff2ee89`+this docs change:
**206 tests, 0 failures, 0 skipped**. iOS/KMP targets compile only on the Mac
(standing, with reason). No native code was changed by this review.

---

## Weekly review 2026-11-24 (cron)

Scope: commits `192582d..2dba055` (v1.6.9 + v1.6.10 wave — map blink fixes,
viewport culling, dot growth/trim strategy, session retention across process
kill) plus the legend/display change `f723305`.

Reviewed clean:
- `GridDiskStore` / `SessionDiskStore` (new disk caches): hold only a verbatim
  copy of the public `/api/grid` response and the session's OWN dots/route.
  No credentials, no tokens, no server-URL secrets (server base is already in
  UserDefaults); atomic tmp+move writes; corrupt or foreign-server files read
  back as nil. Application Support sits under iOS data protection (encrypted
  at rest after first unlock). Contents are the user's own movements + heard
  node ids — same class as the existing survey cache.
- Session persistence (`SurveyController`): UserDefaults carries only own
  camera center, last own fix, and the survey-arming flag; the restored loop
  re-arms state, never auto-transmits beyond the pre-kill behavior.
- Logging sweep of the whole diff: every new `print`/`log` line prints
  COUNTS/TIMES only (dot counts, route lengths, changed-node tallies) — no
  coordinates, node numbers, or names cross a log boundary.
- Render-identity `==` narrowing (`ServerClient.GridRow`/`NodeInfo`): pure
  equality semantics, no data-flow or trust change.
- `Info.plist`/ATS: unchanged since the 2026-11-17 narrowing (still the
  tailnet-domain exception only). No Android changes in the wave beyond the
  legend constant + tests.

Accepted-risk register addition: session/grid caches live unencrypted-at-rest-
until-first-unlock on purpose (rebuildable caches, own-data only) — accepted.

### Verification

`:core:test` + `:android:testDebugUnitTest` at `2dba055`+this docs change:
see cron report for counts (iOS/KMP targets compile only on the Mac —
standing). No native code was changed by this review.

## Weekly review 2026-12-08 (cron)

Scope: everything on main since the 2026-11-24 baseline (`efa5a4b` →
`b4e5839`, 79 commits): the dot-sync spool + wire-contract wave (kind-as-hex
+ `pkt_id` join key), the parity engine, colorblind palette, follow-me
persistence + zoom retention, session lifecycle, survey journal NSLog mirror,
and the iOS build-number plumbing. Server-side findings from this cycle live
in the server repo's SECURITY.md (branch `security/review-2026-12-08`).

### Findings

| # | Severity | Location | Finding | Status |
|---|---|---|---|---|
| SEC-16 | Low | client survey-guid mint (`DotSyncSpool.surveyGuid()` — 8 hex + '1' version token, 32-bit space; `SurveyGuid` object likewise) | 32-bit guids are mass-registerable over the rate-limited `/api/dots` → a position-poisoning oracle on the server's guid→coords join. Fix (≥96-bit CSPRNG hex, Android/core SecureRandom 24-hex + iOS KMP expect/actual `secureGuidHex`, grammar + entropy pin in `SurveyGuidTest`) sits on `security/review-2026-12-01-sec16-wip` (`4c025bf`): 5 files, +66/−22 vs merge-base `ab1d82b`, `git merge-tree` clean against current main, server grammar `[A-Za-z0-9_-]{8,64}` unchanged (wire-compatible with old mints). | **Escalated** (unchanged) — needs Gregory's ruling on the airtime delta (+16 B per `2\|guid` survey ping) and mixed-fleet behavior. Do not merge without it. |
| SEC-23 | Low | `ios/SurveyController.swift:1572` (`NSLog("[survey] %@", msg)` journal mirror, `afcd0b4`) | The survey journal is mirrored verbatim to os_log. The journal contains `recon-forward actor=0x… @ lat,lon` (FOREIGN node nums + positions, line 371) and `implicit ack … @ cx,cy` (cell coords, line 336), plus `clientId.prefix(8)` (= the full client_id — an identifier, not the secret). os_log is device-local (console/sysdiagnose, physical or developer-mode access — out of the threat model), and the mirrored positions are public map data any client can read from `/api/grid`/`/api/nodes`. Crosses the "no coordinates in logs" line this review has held since baseline, however. | **Escalated (recommend one-line redaction)** — redact coord/actor patterns in the NSLog copy only (the in-app journal UI is the user's own device data and should keep them). Not applied here: no Swift toolchain on this host, so an untestable change to a log path is riskier than the finding. |

### Reviewed clean this cycle

- `DotSyncSpool.kt` (+412): SharedPreferences-backed via injected load/save —
  app-private sandbox; holds the client's own dots + foreign "Intercept"
  hears (positions that are public map data) — same accepted class as the
  2026-11-24 session/grid caches. Spool bounded (cap 2000 rows,
  evict-oldest), batches ≤200. No credentials, no other users' data beyond
  what their own reports publish.
- Logging sweep of the 79-commit diff: new `Log.w`/`NSLog` lines carry
  counts, session lifecycle, and exception messages only (spool-cap
  evictions, dots sync-quick acked counts, session-close HTTP codes,
  "server-confirmed dot(s) green", "connected") — no secrets, no keys, no
  other users' names. The one exception is the SEC-23 journal mirror above.
  The `recon-forward` coord journal LINE itself predates the baseline
  (`cd4a160`, 2026-11-06); what's new is only the os_log mirror of it.
- `Info.plist`: only `CFBundleVersion` → `$(CURRENT_PROJECT_VERSION)`
  (build-number plumbing). ATS/`NSAllowsArbitraryLoads` scope unchanged
  since the 2026-11-17 tailnet narrowing. `AndroidManifest.xml`: untouched
  (no new exported components, permissions, or backup rules).
- Wire-contract fix (`11a8a71`): `kind` as hex + `pkt_id` join key — the
  server grades a dot by exact `pkt_id` match; neither client sent it before
  (NULL → never green). Protocol correctness, not a security change; the
  server-side `_validate_report` already uint32-caps `pkt_id`.
- SecureStore/Keychain usage (`Parity.swift` etc.): status codes and counts
  only; no positions in keychain-adjacent logs.
- Android BLE/location permission model: unchanged since baseline
  (no new `ACCESS_FINE_LOCATION` surface).

### Tree hygiene note

The working tree carried a foreign uncommitted `android/build.gradle.kts`
versionCode 67→68 bump (v1.6.17 release prep) plus two untracked
`scratch/` files at review time — left untouched; this commit is
SECURITY.md only (explicit pathspec).

### Verification

`:core:test` + `:android:testDebugUnitTest` at `b4e5839`+this docs change:
see cron report for counts (iOS/KMP targets compile only on the Mac —
standing). No native code was changed by this review.

## Weekly review 2026-12-22 (cron)

Scope: the 12 commits since the last review's native state (`88d333e`,
seed-fix, reviewed read-only on 2026-12-15) through `cab9506` (current
origin/main). All iOS field-verification/performance work (t_95510b1d F1/F2,
t_e84b99a4 drawer latency) + ladder-seed defaults + source-offer notes +
version bumps (1.6.28/71 → 1.6.29/41). Also closes out the 2026-12-15 review:
read-only that cycle, no native commits from it; the seed-fix workstream's
`88d333e` is gradle/BLE-fork plumbing (meshtastic-sdk fork GAV unchanged,
patch committed in-repo under `gates/`) — no security-surface change.

**Findings: none new.** Client attack surface unchanged this cycle.

### Reviewed

- **F1 async session-end flush/close** (`59e29df`): removes DispatchSemaphore
  main-thread waits (up to 700ms×2 per session end) and the `URL(string:)!`
  force-unwrap in `closeSessionNow` — now detached fire-and-forget URLSession
  Tasks. Crash-surface reduction; the session-close NSLog stays
  status-code/count-only; no credentials or positions in the new paths.
- **F2 incremental GridIndex.apply** (`59e29df`, twin mirror `1392f54`): pure
  data-structure change (adopts a payload only when it differs); 4 regression
  tests (`GridIndexUpdateTest`).
- **Drawer-latency instrumentation** (`851ed16`, compile fix `cab9506`):
  opaque Color backings + `DrawerOpen` os_signpost interval +
  `NSLog DRAWER_OPEN_MS` — logs timing-ms and the build string ONLY; no
  positions, node IDs, or credentials (consistent with the counts/timing-only
  logging convention). `cab9506` fixes the signpost API signature (Swift
  compile), no behavior change.
- **Ladder seed defaults** (`c067d70`): `green_top` defaults seed the ladder
  so a failed `/api/ladder` fetch never blanks smart-skip. The payload is
  public read-only server data; no new trust surface.
- **Source-offer notes** (`ebb5f60`, wording `60af2cc`): static GPLv3 §6
  offer text in both settings UIs (iOS drawer / Android dialog) + mailto
  link. No network, storage, or permission change. Android side is
  MainActivity.kt text + version bump only.
- **Manifests/ATS**: `Info.plist`, `AndroidManifest.xml`, and network-security
  config UNCHANGED since the 2026-11-17 tailnet ATS narrowing (verified by
  diff over the window). No new exported components, permissions, or backup
  rules. BLE/location permission model unchanged.
- **Server-side cross-reference**: SEC-30 (2026-12-22, server repo) — a
  Moto-G test-device client secret in the SERVER repo's git history. No
  client impact: the value is a server-issued client key for a DEV-only trust
  gate; client-side credentials remain in Keychain/EncryptedSharedPreferences.

### Tree hygiene note

Local `main` is now level with origin/main — the ladder tie-rungs commits
(`1c494a3`, `3067243`, `30b8eef`, flagged "+3 ahead, pending push approval"
by the 2026-12-21 license sweep) and the iOS wave have been pushed. The
working tree carries untracked `scratch/` harness files from the seed-fix /
Moto-G G7 field sessions — left untouched; this commit is SECURITY.md only
(explicit pathspec).

### Verification

`:core:test` + `:android:testDebugUnitTest` at origin/main tip `cab9506`
(fresh scratch clone, prod-equivalent toolchain): **274 tests (core 245 +
android 29), 0 failures, 0 errors, 0 skipped** — up from 270 at the license
sweep's `30b8eef` run point (the 4 new `GridIndexUpdateTest` cases). iOS-only
KMP targets remain Mac-only (standing). No native code was changed by this
review.
