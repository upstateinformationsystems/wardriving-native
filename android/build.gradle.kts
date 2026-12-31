// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
plugins {
    id("com.android.application") version "9.4.1"
    // AGP 9 has built-in Kotlin (default 2.2.0). Pin it to the SDK artifacts'
    // Kotlin (2.4.x) via the Kotlin compose compiler plugin — the exact mechanism
    // the SDK's own parity-android-app uses (gradle/libs.versions.toml kotlin ref).
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
}

android {
    namespace = "org.wardriving.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.wardriving.android"
        minSdk = 26          // Android 8.0 — BLE foreground services + startForegroundService
        targetSdk = 37
        versionCode = 71
        versionName = "1.6.28"

        // MapLibre ships native libs for every ABI; both field phones are arm64,
        // so ship arm64 only (57 MB → ~20 MB, much faster over the tailnet).
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Pinned signing material (2026-10-24). Sideload updates ONLY install over the
    // same signature, so the key must never change: if ~/.android/debug.keystore is
    // regenerated (new SDK install, different machine) every future update fails with
    // INSTALL_FAILED_UPDATE_INCOMPATIBLE and requires an uninstall. This copy is
    // byte-identical to the key the phone already trusts, so updates keep working.
    signingConfigs {
        create("pinned") {
            storeFile = file("../keystore/pinned.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            // AGP drops v1 (JAR) signing when minSdk >= 24, which leaves a
            // v2-only APK. This phone's OEM installer then rejects sideloaded
            // installs with "package appears to be invalid" while adb installs
            // the very same bytes fine (measured 2026-10-24). v1 costs a few KB
            // (it re-v1-signs with maxSdkVersion 32? no —) and makes the in-app
            // install path work, so sign with all three schemes.
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("pinned")
        }
        debug {
            // Debug over the foreground-service + location; no relt proguard.
            applicationIdSuffix = null
            signingConfig = signingConfigs.getByName("pinned")
        }
    }

    buildFeatures {
        // Expose VERSION_CODE/VERSION_NAME to Kotlin for the in-app update check.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // the shared core (decision engine + bridge)
    implementation(project(":core"))

    // AndroidX for the activity / foreground-service support
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")

    // EncryptedSharedPreferences (MasterKey AES256_GCM) for server credentials
    // — serversJson moves out of plain prefs XML (defense-in-depth).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // kotlinx-coroutines for the service's ticker loop
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Required by the Kotlin Compose-compiler plugin (which pins the built-in
    // Kotlin to 2.4.x for AGP 9): without a Compose runtime on the classpath it
    // fails with "Compose Compiler requires the Compose Runtime". We don't write
    // Compose UI — this runtime only satisfies the compiler's classpath check.
    implementation("androidx.compose.runtime:runtime:1.9.1")

    // SDK BLE transport for real Android BLE (Kable) — Gradle auto-resolves the
    // -android variant for this target.
    implementation("org.meshtastic:sdk-transport-ble:0.2.0")

    // SDK SQLDelight storage — the bridge needs a real StorageProvider on device
    // (SqlDelightStorageProvider + AndroidContextHolder.context).
    implementation("org.meshtastic:sdk-storage-sqldelight:0.2.0")

    // MapLibre Native — the same engine family as the web client's MapLibre GL JS,
    // so raster basemaps + GeoJSON grid/dot/route layers port 1:1.
    implementation("org.maplibre.gl:android-sdk:13.7.1")

    // Shizuku: install updates at shell privilege, bypassing the OEM installer
    // dialog that refuses app-initiated sideloads on this device (2026-10-24).
    implementation("dev.rikka.shizuku:api:12.2.0")
    implementation("dev.rikka.shizuku:provider:12.2.0")

    // WebSocket client for the LIVE feed (t_73627c08 server-confirmed dots).
    // okhttp 4.12.0 was ALREADY on the runtime classpath transitively, so the
    // APK cost is zero; declared explicitly because LiveFeed uses it directly.
    // The REST doctrine in ServerApi (HttpURLConnection + org.json only)
    // stays — this dependency serves the WS channel and nothing else.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation(kotlin("test"))
    // JVM unit tests need REAL org.json (android.jar ships stubs that throw)
    // and a JUnit4 runner (AGP's default unit-test framework).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}