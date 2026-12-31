// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        // WARDRIVING-FORK (2026-12-14, gates/android-seed-fix-2026-12-14/): the
        // patched meshtastic-sdk 0.2.0 fork (branch wardriving/seed-nonfatal:
        // SeedingSession timeout non-fatal — same patch proven on iOS in
        // gates/ble-seed-fix-2026-12-13/) publishes under the SAME GAV to
        // mavenLocal on build machines. First in order so the patched sdk-core
        // wins over Maven Central. Harmless elsewhere: with no org.meshtastic
        // artifacts in ~/.m2 this falls through to central exactly as before.
        // Dependency declarations stay at 0.2.0, untouched.
        mavenLocal()
        google()
        mavenCentral()
    }
}

rootProject.name = "wardriving-native"
include(":core")
include(":android")