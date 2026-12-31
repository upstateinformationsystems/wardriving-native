# Smart-ping source of truth — channel-utilization congestion gate parity

Three-way parity entry for the smart-ping **channel-utilization (congestion)
gate**: pause pings when the LoRa channel is busy, resume when it clears.
Gate semantics are shared: pause threshold 25%, resume threshold 18%, and the
gate fails open (never blocks) when no fresh reading exists.

## Parity table

| Surface | Capture / decode | Consume |
|---|---|---|
| Web | `wardriving/static/client/app.js:2652` — `radioClient.onTelemetry` captures `tel.channelUtilization` into `_lastChUtil` (declared `:146`) | `app.js:426` — `smartGateNext(smartGateState, _lastChUtil, smartCfg, now)` |
| Android | `android/src/main/kotlin/org/wardriving/android/SurveyForegroundService.kt:875-877` — decodes `PortNum.TELEMETRY_APP` → `Telemetry.device_metrics.channel_utilization` into `lastChUtil` (declared `:172`) | `SurveyForegroundService.kt:356` — `ChannelUtilizationGate.next(gate, lastChUtil, settings.smartConfig(), now)` |
| iOS | `ios/shared/src/commonMain/kotlin/org/wardriving/shared/RadioBridge.kt:530` — `watchPackets` decodes `TELEMETRY_APP` (port 67) `device_metrics.channel_utilization` into a timestamped `lastChUtilPct`, exposed via `freshChUtilPct()` (`:96`); reset on disconnect (`:335-336`) | `ios/SurveyController.swift:1001` — `utilPct: bridge.freshChUtilPct(nowMs: bridge.nowMs())` passed to `RadioBridge.tick()` |

Line numbers verified against the working trees at the time of writing
(2026-12-24). Earlier references to `app.js:2848`/`:446` do not match the
current checkout; the verified capture/consume lines are `:2652`/`:426`.

## iOS determination: feasible — YES

- **Transport/SDK:** the Meshtastic SDK engine emits all decoded
  non-`UNKNOWN_APP` packets to `RadioClient.packets` with no port filtering;
  `RadioBridge.watchPackets` collected them but previously branched only on
  `TEXT_MESSAGE` and `POSITION_APP`, silently dropping `TELEMETRY_APP`.
  (Investigation: card t_d3f187d1.)
- **Firmware:** Meshtastic firmware emits `TELEMETRY_APP` (67) carrying
  `DeviceMetrics.channel_utilization` (protobuf field 3, float) over the BLE
  PhoneAPI link, roughly once a minute to a connected client, regardless of
  the 1800 s mesh-broadcast interval; remote-node telemetry remains
  mesh-interval-bound. (Investigation: card t_73a34df4.)
- **Result:** iOS now decodes `TELEMETRY_APP` in `watchPackets` (commit
  `3c5b0cc`) and feeds the shared `ChannelUtilizationGate` via
  `freshChUtilPct()` (commit `a73edd0`, `SurveyController.swift:1001`). The
  gate, passive hard-gate, and `trackIfEnabled` semantics were untouched.

## iOS staleness rule

`freshChUtilPct(nowMs)` returns the last decoded value only while
`nowMs - lastChUtilAtMs <= cfg.staleAfterMs` (300_000 ms, the `SmartConfig`
default); older readings return `null`, and the stored value is cleared on
disconnect. This is load-bearing: `ChannelUtilizationGate.next` refreshes its
timestamp on every non-null reading, so without source-side staleness a single
high reading would block pings forever. With it, the gate fails open.

## Canonical source of truth

The smart-ping / smart-backoff **decision logic** exists in three copies, and
they must make identical decisions on every platform — the whole smart-ping
program (when to ping, when to back off, when the congestion gate pauses)
depends on Android, iOS, and web agreeing. The canonical order is:

1. **The web `app.js` spec** — `smartPingDecision` /
   `smartGateNext` / `smartBackoff` in
   `wardriving/static/client/app.js` (in `wardriving-dev` and
   `wardriving-server`). This is the original behaviour; the Kotlin ports
   reproduce it.
2. **The `core/` Kotlin port** — `core/src/main/kotlin/org/wardriving/core/SmartPing.kt`
   and `core/src/main/kotlin/org/wardriving/core/SmartBackoff.kt`. This is
   the Android reference implementation and the canonical copy for the
   Kotlin side.
3. **The iOS mirror** — `ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartPing.kt`
   and `ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartBackoff.kt`.
   These MUST mirror the `core/` copies. They are not independent
   implementations; a one-sided edit here silently breaks the three-way
   parity (web ↔ Android ↔ iOS).

The web copy is covered by `tests/test_smart_ping_decision.py` and
`tests/test_smart_backoff.py` in the web repos.

### Drift check

An automated check compares each `ios/shared` copy against its `core/`
twin, normalizing **only** these cosmetic variants (see
`docs/SMART_PING_DRIFT_INVENTORY.md` §2):

- the `package` line (`org.wardriving.core` vs `org.wardriving.shared`);
- `java.lang.Double.isNaN(<expr>)` ↔ `<expr>.isNaN()`;
- `java.lang.Math.min(<a>, <b>)` ↔ `minOf(<a>, <b>)`;
- the `SmartConfig.enabled` doc comment (whitespace/comment-text only).

Anything else — a changed constant, threshold, branch, function signature,
or non-comment text — is real drift and must fail the check. Imports, blank
lines, and other comments are **not** normalized.

The check lives as a test in the `core` test source set
(`core/src/test/kotlin/org/wardriving/core/`) and runs under the normal
Gradle test task:

```bash
./gradlew :core:test
```

(as does `./gradlew -p ios/shared jvmTest` for the iOS shared module).
*Status: the drift-check test is being added under card t_9daa153c; until it
lands, verify parity manually with a normalized `diff -u` of each pair
(core → ios/shared) and confirm only the variants above differ.*

### Changing decision logic

1. Change the canonical copy first: the web `app.js` spec and the `core/`
   Kotlin port.
2. Mirror the change into the `ios/shared` copies in the **same** change.
3. Run the drift check (`./gradlew :core:test`) plus
   `./gradlew -p ios/shared jvmTest` and the web parity test
   (`python -m pytest tests/test_smart_ping_decision.py
   tests/test_smart_backoff.py` in the web repo). All must pass before
   the change is complete.

### Long-term fix (not done yet)

The copies should eventually collapse into a single KMP module consumed by
both clients, eliminating the hand-mirroring. That is not done yet because
`core` is currently a plain `kotlin("jvm")` module (it uses JVM-only calls
such as `java.lang.Double.isNaN` / `java.lang.Math.min`) and `ios/shared` is
a separate Kotlin Multiplatform Gradle build, not a module of the root
build — merging them requires converting `core` to KMP and re-homing the
shared decision logic so both clients depend on one copy.

## Verification

- `:compileKotlinIosSimulatorArm64` — BUILD SUCCESSFUL.
- `:core:test` `UtilizationGateTest` + `SmartPingDecisionTest` — PASS
  (hysteresis `[10, 25, 24, 26, 18] -> [F, T, T, T, F]`; stale fails open).
- No on-device iOS run was performed (Linux host, no Xcode/hardware); gate
  behaviour was verified at the shared gate level plus tick wiring inspection.
