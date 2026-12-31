# Smart-ping / SmartBackoff duplicated decision logic — drift-check inventory

Inventory for an automated core <-> ios/shared drift check. Verified
2026-12-27 against the working tree of `wardriving-native` (HEAD `66f9030`).
A downstream engineer should be able to write the drift check and its CI
hook from this file alone.

## 1. Duplicated decision logic — exact paths

Two Kotlin copies of each decision engine exist, plus the web JS original:

| Engine | Android / `core` copy | iOS `shared` copy |
|---|---|---|
| SmartPing | `core/src/main/kotlin/org/wardriving/core/SmartPing.kt` (170 lines) | `ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartPing.kt` (170 lines) |
| SmartBackoff | `core/src/main/kotlin/org/wardriving/core/SmartBackoff.kt` (173 lines) | `ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartBackoff.kt` (171 lines) |

Callers only (no re-implementation): `android/.../SurveyForegroundService.kt`
(imports `org.wardriving.core.SmartPing` / `SmartBackoff`),
`ios/shared/.../RadioBridge.kt` and `ios/SurveyController.swift` (consume
`SmartPing.decide` via the shared module; Swift files only reference the
decisions in comments).

Web original (third copy, JS): `wardriving/static/client/app.js`
(`smartPingDecision` at :311, `smartGateNext` at :253, `smartBackoff` state
at :155) — present in both `wardriving-dev` and `wardriving-server`.
Covered by `tests/test_smart_ping_decision.py` and
`tests/test_smart_backoff.py` in both repos.

No other copies exist: `find` for `SmartPing.kt` / `SmartBackoff.kt` returns
exactly the four Kotlin files above; a repo-wide grep for
`smartPingDecision` / `smartGateNext` / `smartBackoff` finds only the web
`app.js` files and the Python tests.

## 2. Current core <-> ios/shared diffs and tolerated cosmetic variants

Raw `diff -u` (core -> ios/shared), 2026-12-27:

### SmartPing.kt — 3 hunks, all cosmetic

1. Package line: `package org.wardriving.core` -> `package org.wardriving.shared`.
2. `java.lang.Double.isNaN(v.toDouble())` -> `v.toDouble().isNaN()`.
3. `java.lang.Math.min(cfg.resumeThresholdPct, pause)` -> `minOf(cfg.resumeThresholdPct, pause)`.

### SmartBackoff.kt — 2 hunks, both cosmetic

1. Package line (as above).
2. Comment-only reformat on the `SmartConfig.enabled` field: the core copy
   carries a 2-line `//` comment block; the ios/shared copy collapses it to
   a single trailing comment (`val enabled: Boolean = true,  // smart by
   default (Gregory 2026-10-31)`). No code difference.

### Tolerated-variant list for the drift check (normalize exactly these)

Normalize ONLY:

- (a) the `package` line — drop or canonicalize `org.wardriving.core` vs
  `org.wardriving.shared`;
- (b) `java.lang.Double.isNaN(<expr>)` <-> `<expr>.isNaN()`;
- (c) `java.lang.Math.min(<a>, <b>)` <-> `minOf(<a>, <b>)`;
- (d) the `SmartConfig.enabled` doc comment (whitespace/comment-text only).

Anything else — a changed constant, threshold, branch, function signature,
or non-comment text — is real drift and must FAIL the check. Do not
normalize imports, blank lines, or other comments beyond (d).

## 3. How tests are run

### `core` (Android shared Kotlin/JVM)

- Module: `:core` (declared in root `settings.gradle.kts` alongside
  `:android`; `ios/shared` is a SEPARATE Gradle build, not a module of
  this one).
- Command: `./gradlew :core:test`
  (targeted: `./gradlew :core:test --tests "org.wardriving.core.SmartPingDecisionTest" --tests "org.wardriving.core.SmartBackoffTest"`)
- Framework: Kotlin `kotlin("test")` (JUnit 5 via `useJUnitPlatform()` in
  `core/build.gradle.kts`).
- Relevant tests: `core/src/test/kotlin/org/wardriving/core/SmartPingDecisionTest.kt`
  and `.../SmartBackoffTest.kt`. Verified 2026-12-27: both pass
  (`BUILD SUCCESSFUL`, `--offline`).
- Full-suite evidence also lives in `GATES.pre-release-parity.md:138`
  (`./gradlew :core:test --console=plain`) and `GATES.dot-parity-three-way.md:25`.

### `ios/shared` (Kotlin Multiplatform)

- Separate build: `./gradlew -p ios/shared jvmTest` — runs the
  `commonTest` suite (`ios/shared/src/commonTest/kotlin/org/wardriving/shared/CongestionGateTest.kt`)
  on the JVM target (`kotlin("test")`, `useJUnitPlatform()` in
  `ios/shared/build.gradle.kts`). Verified 2026-12-27: `BUILD SUCCESSFUL`
  (`--offline`).
- `iosSimulatorArm64Test` / `iosArm64Test` require macOS/Xcode and are
  disabled on this Linux host — do not use them as the CI gate.

### CI — current state: NO CI exists for wardriving-native

- `wardriving-native` has NO `.github/workflows/` directory (its `origin`
  is a local bare repo). Tests are run by humans / gate scripts only.
- The only GitHub Actions CI in the project is the web repo's:
  `wardriving-dev/.github/workflows/ci.yml` (identical copy in
  `wardriving-server/.github/workflows/ci.yml`), single job `test`,
  Python only: `ruff check .` + `python -m pytest -q` + `pip-audit`.
  It never runs Gradle.

Therefore the drift-check CI hook has to be CREATED, not wired into an
existing job: add a workflow under `wardriving-native/.github/workflows/`
(a new directory) whose job runs at minimum
`./gradlew :core:test` and the normalized core<->ios/shared diff check
from §2, and `./gradlew -p ios/shared jvmTest` if the host allows it.
(If native CI is later hosted elsewhere, the hook location is that new
workflow file — there is no existing one to point at.)

## 4. Parity GATES / docs location for the canonical-source statement

- The smart-ping parity doc already exists:
  `docs/SMART_PING_SOURCE_OF_TRUTH.md` — three-way (web / Android / iOS)
  parity table for the channel-utilization congestion gate, citing
  `:core:test` `UtilizationGateTest` + `SmartPingDecisionTest`.
  **The canonical-source statement belongs in this file** (e.g. a short
  "Canonical source" section stating which copy — `core` — is authoritative
  and that `ios/shared` must be kept in sync by the drift check). Do not
  create a second smart-ping doc.
- Related GATES ledgers (for cross-reference, not the home for the
  statement): `GATES.md` (G3 port-ping-decision, :30), and
  `gates/smart-off-cadence-2026-12-12.md` (already carries a manual
  core<->ios/shared SmartBackoff sync CHECK at :49),
  `gates/smartping-greenfix-2026-12-23.md`,
  `gates/skip-dot-classification-2026-11-29.md`.
- `docs/` convention: only two files currently (`SMART_PING_SOURCE_OF_TRUTH.md`,
  `ios-map-render-options.md`) — this inventory is committed there as
  `docs/SMART_PING_DRIFT_INVENTORY.md`.

## Summary for the drift-check author

- Compare the two pairs in §1, normalizing ONLY variants (a)-(d) in §2.
- Gate on `./gradlew :core:test` (kotlin.test/JUnit 5, `:core`) and
  `./gradlew -p ios/shared jvmTest` (separate build).
- There is no existing CI to hook into — create
  `wardriving-native/.github/workflows/` (new).
- Put the canonical-source statement in
  `docs/SMART_PING_SOURCE_OF_TRUTH.md`.
