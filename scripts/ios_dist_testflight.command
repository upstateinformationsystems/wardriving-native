#!/bin/bash
# tf54 TestFlight dist dispatch (2026-12-30) — rebuild of the lost t4c6_dist5 v5
# (Dec 27 proven pattern): Aqua session, in-session keychain unlock, paid team
# FG55DKB67D. Builds ~/wardriving-native @ fix/heard-dot-publish-2026-12-30.
LOG=/tmp/tf54-dist.log
exec >>"$LOG" 2>&1
echo "=== tf54 dist start $(date -u +%FT%TZ) ==="
cd "$HOME/wardriving-native" || { echo "NO-REPO"; exit 1; }
echo "HEAD: $(git log --oneline -1)"
echo "BRANCH: $(git branch --show-current)"

# --- keychain context (t4c6-v5 proven: unlock + partition INSIDE the Aqua session) ---
set -a
. "$HOME/.secrets/macbook.env" 2>/dev/null
set +a
: "${MAC_LOGIN_PW:?MAC_LOGIN_PW missing}"
security unlock-keychain -p "$MAC_LOGIN_PW" "$HOME/Library/Keychains/login.keychain-db" && echo "UNLOCK-OK" || echo "UNLOCK-FAIL"
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$MAC_LOGIN_PW" "$HOME/Library/Keychains/login.keychain-db" && echo "PARTITION-OK" || echo "PARTITION-FAIL"
unset MAC_LOGIN_PW

# --- JDK 21 (probe known dirs, then system) ---
export JAVA_HOME="$(ls -d "$HOME"/tools/jdk*/Contents/Home 2>/dev/null | while read -r j; do [ -x "$j/bin/java" ] && echo "$j" && break; done)"
[ -z "$JAVA_HOME" ] && export JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null)"
export PATH="$JAVA_HOME/bin:$PATH"
echo "JAVA_HOME=$JAVA_HOME"

# --- 1. KMP release framework ---
echo "=== GRADLE RELEASE LINK start $(date -u +%FT%TZ) ==="
./gradlew -p ios/shared linkReleaseFrameworkIosArm64
echo "GRADLE-RC=$?"

# --- 2. Release archive (generic iOS device; export re-signs for App Store) ---
echo "=== ARCHIVE start $(date -u +%FT%TZ) ==="
rm -rf build/tf54
xcodebuild -project ios/Wardriving.xcodeproj -scheme Wardriving -configuration Release \
  -destination "generic/platform=iOS" -allowProvisioningUpdates \
  'FRAMEWORK_SEARCH_PATHS=$(SRCROOT)/shared/build/bin/iosArm64/releaseFramework' \
  -archivePath "$PWD/build/tf54/Wardriving.xcarchive" archive
echo "ARCHIVE-RC=$?"

# --- 3. Export (App Store distribution re-sign) ---
echo "=== EXPORT start $(date -u +%FT%TZ) ==="
mkdir -p build/tf54/exportopts
cat > build/tf54/exportopts/ExportOptions.plist <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>method</key>
	<string>app-store-connect</string>
	<key>teamID</key>
	<string>FG55DKB67D</string>
	<key>signingStyle</key>
	<string>automatic</string>
	<key>uploadSymbols</key>
	<true/>
	<key>destination</key>
	<string>export</string>
</dict>
</plist>
PLIST
xcodebuild -exportArchive -archivePath "$PWD/build/tf54/Wardriving.xcarchive" \
  -exportPath "$PWD/build/tf54/export" \
  -exportOptionsPlist build/tf54/exportopts/ExportOptions.plist \
  -allowProvisioningUpdates
echo "EXPORT-RC=$?"

# --- 4. IPA verification ---
echo "=== IPA check ==="
ls -la build/tf54/export/ 2>/dev/null
IPA=build/tf54/export/Wardriving.ipa
if [ -f "$IPA" ]; then
  rm -rf build/tf54/ipa_check
  unzip -o -q "$IPA" -d build/tf54/ipa_check Payload/Wardriving.app/info.plist Payload/Wardriving.app/embedded.mobileprovision 2>/dev/null
  echo "--- info.plist:"
  plutil -p build/tf54/ipa_check/Payload/Wardriving.app/info.plist 2>/dev/null | grep -E "CFBundleShortVersionString|CFBundleVersion|ITSAppUsesNonExemptEncryption"
  echo "--- embedded profile:"
  security cms -D -i build/tf54/ipa_check/Payload/Wardriving.app/embedded.mobileprovision 2>/dev/null | plutil -p - 2>/dev/null | grep -E "get-task-allow|ExpirationDate|\"Name\"" | head -4
else
  echo "NO-IPA"
fi
echo "=== tf54 dist end $(date -u +%FT%TZ) ==="