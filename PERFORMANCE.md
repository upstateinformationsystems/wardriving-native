# Wardriving native — performance ledger

Code-inspection measurements (no device on this host; Android unit suites
compile-verify Kotlin changes). Week of 2026-11-13.

## Snapshot 2026-11-13 (weekly perf review)

### Android MapLibre re-tessellation (kanban t_81acbbea) — FIXED

Before: every `LiveState` event → `MapController.render()` → all **five**
GeoJSON sources (`grid`, `client-path`, `dots`, `nodes`, `live`) rebuilt to
strings and re-set unconditionally. A dot-only or GPS-only tick re-tessellated
the ~1,000-polygon grid on the UI thread; and because the server's SWR cache
re-serves byte-identical grids while idle, even the 10–15 s poll re-set a grid
that had not changed. iOS already gates exactly this with a visible
fingerprint (`SurveyController.gridFingerprint`, 2026-11-12 flash report) —
Android was the parity gap.

After (`MapController.setIfChanged`): each source's input list (data classes
with structural equality) is compared to the last rendered content; unchanged
sources skip `setGeoJson` entirely (no string build, no re-tessellation).
Presentation changes that repaint identical inputs (basemap style rebuild,
overlay mode, palette) clear the memo. Expected on a still survey: 4/5 sources
skipped per GPS tick, grid skip on every unchanged poll.

### BLE scan duty cycle — no change needed

`RadioFinder` is discovery-only: `SCAN_MODE_LOW_LATENCY` + a service-UUID
filter, scans only while the user is connecting a radio, `stopScan` in a
`finally`. There is no continuous background BLE scan to duty-cycle on Android
(the "scan window battery" issue is iOS-side, see FOR GREGORY in the cron
report). Touching LOW_LATENCY → LOW_POWER here would trade connect reliability
for a duty cycle that only runs in a dialog — not worth it.

### Poll cadences (unchanged baselines)

| client | cadence | per-poll work |
|---|---|---|
| Android survey loop | ~15 s tick + backoff; noise 60 s | fetch grid, paint if non-empty |
| iOS grid poll | 10 s (web parity); nodes 30 s; noise 60 s; health 15 s | fingerprint gate already skips unchanged overlay reloads |
| PWA | 10 s adaptive → 60 s hidden | full FC rebuild per poll (server-gz 36 KB @ ~1k cells) |

Server side: cold `/api/grid` rebuild dropped 10.4–12.2 s → 1.1–1.3s this week
(server PERFORMANCE.md), so a client that misses the SWR window (fresh
install, 120 s stale ceiling) now waits ~1.4 s instead of ~11.5 s — regression
guard for the old 15 s-timeout cell-drop cycle.

## Candidates (not implemented)

- iOS BLE scan-window battery drain: needs on-device power measurement before
  any duty-cycle change can keep detection rates (FOR GREGORY).
- Android `render()` memo stores last input lists (~hundreds of KB worst
  case); revisit cell counts if grids grow 10×.
- Delta-tiled grid protocol (shared with server) — see server PERFORMANCE.md.

## Weekly review 2026-11-18 — no native changes needed

- v1.6.7 security wave reviewed for perf: EncryptedSharedPreferences holds
  ONLY the serversJson secret blob (all non-secret settings stay in plain
  prefs); cred reads occur per authenticated request, not per ping-loop —
  one Tink decrypt per request (~ms), bounded, not a battery axis. iOS
  Keychain SecureStore.read is the same shape.
- Android `setIfChanged` skip-unchanged gate (083df77) intact on main; BLE
  scan duty cycle unchanged; field proof of the battery gate rides on the
  next survey (device-side, natural).
- iOS BLE scan-window battery drain remains an OPEN Gregory decision (every
  duty-cycle tweak trades detection range; needs on-device power numbers,
  and this box has no Mac).

Server-side 2026-11-18 headline (see wardriving-server PERFORMANCE.md): cold
grid rebuild 1.66s -> 0.54s via co-travel bisect + per-replay ladder memos —
clients keep the same 10–60 s adaptive poll; the blocking branch (cold-cache
caller wait) shrinks accordingly.

## Weekly review 2026-11-25 — dot-sync spool churn fixed (Android parity to iOS batch)

The brand-new dot-sync pipeline (aab3870 iOS / 5093723 Android) enqueued via
`DotSyncSpool.enqueueRow` PER CHANGED DOT inside `syncDots` — each call is a
full load + JSON parse + (latched) coalesce + JSON serialize + `apply()` of
the WHOLE durable spool. iOS never had this: its `enqueue([DotSyncRow])` is
batch-shaped at the funnel (one load/save per paint pass). A latched drive
(>400 pending, keeps folding) holds up to 2,000 rows with folded `acked_ids`
ledgers, so an Android paint pass with k changed dots rewrote a multi-hundred
KB JSON blob k times — O(dots × rows) churn on the service thread, the classic
battery axis.

FIX (behavior-preserving): core gains `enqueueRows(rows, srv)` — one load,
append-all with the identical per-row normalization, ONE latch check +
coalesce + save; `enqueueRow` is now a one-row wrapper over it. Android
`syncDots` collects the pass's changed dots and calls it once. Differential
test `DotSyncSpoolBatchTest` (4 tests): randomized 160-batch drive (>1,500
rows, latch transition + heavy folds + second-server rows + acked_ids rows
included) asserts the batched spool is IDENTICAL to sequential per-row calls
after every batch (rows + latch), plus one-save-per-pass and empty-batch-
no-op pins, plus an exact latch-gate-boundary case. Suite: core 197 (incl.
new 4) + android 24, 0 failures.

iOS needs no change (already batched). Remaining dot-sync perf/feature items
FOR GREGORY (see server PERFORMANCE.md for the numbers): folded rows carry an
UNCAPPED `acked_ids` ledger while the server stores/acks at most 1,001 ids per
row — a fold row past 1,000 folded ids can never fully ack, so it resends
every 60 s forever and the pending chip never clears. Either cap the client
ledger (changes the trim-frontier semantics) or raise the server cap; feature
decision, numbers on record.

Server-side 2026-11-25 headline: perf branch REBUILT onto current main as
`perf/review-2026-11-25` (prod promoted today to 4e66032 without it); new
`/api/dots` ingest measured healthy (200-row batch ≈ 30–110 ms first send,
`have(500)` ≈ 2 ms).

## Weekly review 2026-12-02 — no new native perf changes; SEC-16 WIP recovered from the crashed security run

Window content was Mac gate scripts, version chips, marker shape, and the
server-switch clears-session-dots requests (Gregory 2026-12-01 — clears own
local session state; no re-upload path added). No new hot-path, poll-cadence,
BLE-duty, or spool-churn regressions found; last week's enqueueRows batch fix
holds (core 220 + android 24, 0 failures).

RECOVERY (not native perf, flagged here because it sat uncommitted in this
working tree): yesterday's security cron died mid-run (model-response
timeout) leaving SEC-16 uncommitted — survey-guid mint moved from an 8-hex
(32-bit, mass-registerable => position-poisoning oracle on the server
guid->coords join) to a >=96-bit CSPRNG mint (JVM SecureRandom; iOS KMP
expect/actual secureGuidHex on NSUUID). Recovered as branch
`security/review-2026-12-01-sec16-wip` (4c025bf), suite force-rerun: core
220 + android 24, 0 failures. NOT merged: the on-air cost is +16 bytes per
`2|<guid>` survey ping (12 -> 28 chars text; well under the 237-byte
Meshtastic text cap, no fragmentation risk — but it IS shared-channel
airtime) and mixed-fleet semantics are a ruling call. iOS part is
needs-Mac-verify (this box cannot compile the ios/shared KMP targets).

## 2026-12-09 review note (weekly perf cron)

No native code changes this cycle. The poll-path grid gate (t_81acbbea —
updateGrid no-ops on decay-only churn) landed in main (e77e3ca, shipped in
v1.6.16/versionCode 67). The dot-sync wire-contract fix (11a8a71: kind
as hex + pkt_id join key) is protocol correctness; the DotSyncSpool stays
bounded (cap 2000 rows, batches <=200). Server-side this week: the
/api/stats cache was re-cut onto the Option-B main (see the wardriving-
server PERFORMANCE.md, branch perf/review-2026-12-09). iOS BLE-scan-window
battery drain and the MapLibre restyle cadence remain standing carry-overs —
no new native poll-path work to measure this cycle.
