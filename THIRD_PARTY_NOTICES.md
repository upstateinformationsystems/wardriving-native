# Third-Party Notices — wardriving-native

This project is licensed under GPL-3.0-or-later (see [LICENSE](./LICENSE)).
This file inventories third-party components and their obligations, per the
annual license-compliance sweep.

## Libraries linked into the shipped app (Android + iOS)

| Component | License | Obligation under GPLv3 |
|---|---|---|
| [Meshtastic Kotlin SDK](https://github.com/meshtastic/meshtastic-sdk) (`org.meshtastic:sdk-core`, `sdk-transport-ble`, `sdk-storage-sqldelight`) | GPL-3.0-or-later | Copyleft. Links into the app; app is GPL-3.0-or-later — consistent. Complete source of both app and SDK is public; see source-offer below. |
| `org.meshtastic:protobufs` (transitive) | GPL-3.0-or-later | Same as SDK. |
| [MapLibre Native Android](https://github.com/maplibre/maplibre-native) (`org.maplibre.gl:android-sdk:13.7.1`) | BSD-2-Clause | Must reproduce the copyright notice in documentation/materials — done here and by the library's on-map attribution control. |
| [OkHttp](https://github.com/square/okhttp) | Apache-2.0 | Keep notice of Apache-2.0 usage; compatible. |
| [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) | Apache-2.0 | Compatible. |
| [Kotlin stdlib](https://github.com/JetBrains/kotlin) | Apache-2.0 + Kotlin runtime exception | Compatible. |
| [SQLDelight](https://github.com/sqldelight/sqldelight) (transitive via sdk-storage-sqldelight) | Apache-2.0 | Compatible. |
| [Kable](https://github.com/JuulLabs/kable) (iOS BLE, via ios/shared) | Apache-2.0 | Compatible. |
| [Shizuku client API](https://github.com/RikkaApps/Shizuku-API) (`dev.rikka.shizuku:api/provider:12.2.0`) | MIT | Preserve copyright notice; compatible. |
| AndroidX (`appcompat`, `activity-ktx`, `core-ktx`, `compose.runtime`) | Apache-2.0 | Compatible. |
| [AndroidX Security Crypto](https://developer.android.com/jetpack/androidx/releases/security) (`androidx.security:security-crypto:1.1.0-alpha06`) | Apache-2.0 | Compatible. Used for `EncryptedSharedPreferences` (server credential store); transitively pulls Google Tink (Apache-2.0) — also compatible. |
| Apple system frameworks (MapKit, CoreBluetooth, CoreLocation, SwiftUI, UIKit, Security/Keychain) | OS license | No redistribution obligation. |

## Test-only dependencies (not linked into shipped artifacts)

| Component | License | Note |
|---|---|---|
| JUnit 4 (`junit:junit:4.13.2`) | EPL-1.0 | EPL-1.0 is NOT GPL-compatible as linked code; JUnit is `testImplementation`-only and is not linked into or shipped with the APK/IPA — no obligation attaches to the distributed app. Do NOT let this move into a runtime configuration. |
| `org.json:json:20240303` | JSON.org (MIT-style) | Test-only; compatible. |
| kotlinx-coroutines-test, kotlin-test | Apache-2.0 | Test-only. |

## Build toolchain (not shipped)

Gradle, Android Gradle Plugin, Kotlin compiler, the Kotlin/Native toolchain —
Apache-2.0 / proprietary build tools; no obligations attach to outputs.

## Map data (content, not software)

Base map tiles are served by the wardriving-server web client, not bundled
here. The native app renders the server's GeoJSON grid over MapLibre/MapKit
base maps; OSM data attribution © OpenStreetMap contributors (ODbL) is shown
by the map control.

## Source-offer (GPLv3 §6) — DISTRIBUTION OBLIGATION

The Android APK is distributed to users via the in-app updater (funnel URL,
hosted by wardriving-server under `wardriving/static/client/`) and via
manual sideload; iOS builds go to registered devices (TestFlight/App Store).
**The complete corresponding source for every build we distribute — including
all dependencies and modifications, notably the patched Meshtastic Kotlin SDK
(bundled under `meshtastic-sdk-fork/` in the source release) — is available
at no charge to anyone, in this repository and in the companion repositories
linked at the project's open-source page,
https://buffalora.org/opensource/.**
This paragraph is the written offer accompanying
distribution. Signing keys are our private keys (a normal practice that does not
affect corresponding-source availability). For App Store builds, GPL v3 is
compatible with the App Store under GPLv3's explicit patent/app-store terms
(§11); the App Store's "no further restrictions" clause is met by GPLv3
per FSF guidance.
