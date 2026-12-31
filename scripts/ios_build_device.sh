#!/usr/bin/env bash
# Build the iOS app for a PHYSICAL device (device framework search order
# matters: Xcode 27 ld errors on a platform-mismatched -framework candidate,
# so the device build must pass the device framework path explicitly).
# Usage: scripts/ios_build_device.sh <device-name-or-udid>   (run from repo root)
set -euo pipefail
cd "$(dirname "$0")/.."
DEV="${1:?usage: ios_build_device.sh <device-name-or-udid>}"
# JAVA_HOME default: probe the known JDK dirs (the Mac and the agent box drift
# their JDK dir names between installs; a hard-coded one silently breaks builds).
JAVA_HOME="${JAVA_HOME:-$(ls -d "$HOME"/tools/jdk*/Contents/Home "$HOME"/tools/jdk* 2>/dev/null | while read -r j; do [ -x "$j/bin/java" ] && echo "$j" && break; done)}"
export JAVA_HOME
./gradlew -p ios/shared linkDebugFrameworkIosArm64
xcodebuild -project ios/Wardriving.xcodeproj -scheme Wardriving -configuration Debug \
  -destination "id=$DEV" -allowProvisioningUpdates \
  'FRAMEWORK_SEARCH_PATHS=$(SRCROOT)/shared/build/bin/iosArm64/debugFramework' \
  build
APP=$(find ios/build -name 'Wardriving.app' -path '*Debug-iphoneos*' | head -1)
SIGNED=$(ls -td "$HOME"/Library/Developer/Xcode/DerivedData/Wardriving-*/Build/Products/Debug-iphoneos/Wardriving.app 2>/dev/null | head -1)
# xcodebuild lands in DerivedData unless BUILD_DIR is overridden; an old
# UNSIGNED copy under ios/build installs with 0xe800801c "No code signature
# found" (hit 2026-11-27). Prefer the newest signed DerivedData product.
if [ -n "$SIGNED" ] && codesign --verify "$SIGNED" 2>/dev/null; then APP="$SIGNED"; fi
[ -n "$APP" ] || { echo "no Wardriving.app artifact found" >&2; exit 1; }
xcrun devicectl device install app --device "$DEV" "$APP"
xcrun devicectl device process launch --device "$DEV" org.wardriving.ios
