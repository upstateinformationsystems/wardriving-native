#!/usr/bin/env bash
# Reproduce the patched Meshtastic Kotlin SDK used by wardriving-native, and
# publish it to mavenLocal under the SAME GAV the app declares (0.2.0), so the
# app build resolves the patched artifacts instead of Maven Central.
#
# Option A (from this bundled tree — simplest):
#   cd meshtastic-sdk-fork && ./gradlew --no-daemon :core:publishToMavenLocal
#
# Option B (from a fresh upstream clone — proves the patch applies):
#   git clone https://github.com/meshtastic/meshtastic-sdk.git && cd meshtastic-sdk
#   git checkout -b wardriving/seed-nonfatal v0.2.0
#   git apply /path/to/wv-sdk-fork-v0.2.0-to-wardriving-tip.patch   # or: git am < each commit
#   ./gradlew --no-daemon :core:publishToMavenLocal
#
# Then build wardriving-native normally; settings.gradle.kts lists mavenLocal()
# first, so org.meshtastic:sdk-*:0.2.0 resolves to the patched build.
set -euo pipefail
cd "$(dirname "$0")"
./gradlew --no-daemon :core:publishToMavenLocal
echo PUBLISH-OK
