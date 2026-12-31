# meshtastic-sdk-fork — patched Meshtastic Kotlin SDK (Complete Corresponding Source)

This directory is the **complete corresponding source** of the patched
Meshtastic Kotlin SDK that the Wardriving apps link against, as required by
GPL-3.0 §6 (the Corresponding Source includes the source of linked/modified
libraries — a patched fork means the *fork*, not just upstream).

## What this is

| | |
|---|---|
| Upstream | https://github.com/meshtastic/meshtastic-sdk (GPL-3.0-or-later) |
| Base | upstream tag **v0.2.0** (commit `1314f57`) |
| Fork branch | `wardriving/seed-nonfatal` = v0.2.0 + **2 commits** |
| Fork commits | `f8a9253` fix(engine): treat SeedingSession handshake timeout as non-fatal |
| | `28439c5` build: pin published GAV to 0.2.0 |
| Total diff vs base | 2 files, +22/−5 lines (`wv-sdk-fork-v0.2.0-to-wardriving-tip.patch`) |

The two patches:
1. **MeshEngine.kt** — a silent radio seed (SeedingSession handshake timeout)
   becomes NON-FATAL: the SDK warns and proceeds Ready without a session
   passkey, mirroring the official Meshtastic-Apple app (some radios never
   answer `get_owner_request`; failing the whole handshake stranded otherwise
   usable sessions). Stage 1/2 timeouts remain fatal (upstream behavior).
2. **build.gradle.kts** — pins the published GAV to exactly `0.2.0` so the
   patched artifacts resolve under the same coordinates the app declares
   (`org.meshtastic:sdk-*:0.2.0`) via `mavenLocal()`.

## Contents

- `wv-sdk-fork-v0.2.0-to-wardriving-tip.patch` — the full diff v0.2.0 → fork tip (reviewable in 30 seconds).
- `wardriving-seed-nonfatal.bundle` — git bundle with the complete fork branch history (provenance; verified by test-fetch).
- This tree — the complete SDK source at the fork tip (what actually builds).

## How the app build consumes it

`wardriving-native/settings.gradle.kts` lists `mavenLocal()` FIRST in
dependency resolution, so on a build machine where the fork has been published
to `~/.m2`, `org.meshtastic:sdk-core:0.2.0` resolves to the PATCHED artifact
instead of Maven Central. With nothing in `~/.m2` the build falls through to
Maven Central (unpatched) exactly as upstream — the dependency declarations
themselves stay at `0.2.0`, untouched.

## Reproduce the patched SDK

```sh
./publish-to-maven-local.sh        # from this directory; publishes :core to ~/.m2 under GAV 0.2.0
```

Or from a fresh upstream clone (proves the patch applies):

```sh
git clone https://github.com/meshtastic/meshtastic-sdk.git && cd meshtastic-sdk
git checkout -b wardriving/seed-nonfatal v0.2.0
git apply /path/to/this-dir/wv-sdk-fork-v0.2.0-to-wardriving-tip.patch
./gradlew --no-daemon :core:publishToMavenLocal
```

Then build wardriving-native normally.

## Provenance

Extracted 2026-12-16, read-only, from the operator's build machine
(`~/meshtastic-sdk-fork`, branch `wardriving/seed-nonfatal`, clean working
tree). Checksums (md5) recorded in the release audit report. The fork lives on
no public remote; this bundle is the authoritative copy distributed with the
source offer.
