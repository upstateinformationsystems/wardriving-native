// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
plugins {
    kotlin("multiplatform") version "2.4.10"
}

group = "org.wardriving"
version = "0.1.0"

kotlin {
    // Device + Apple-silicon simulator — the two targets our builds need.
    // Plain binaries.framework (no CocoaPods needed on this machine).
    iosArm64 {
        binaries.framework {
            baseName = "WardrivingShared"
            isStatic = true
        }
    }
    iosSimulatorArm64 {
        binaries.framework {
            baseName = "WardrivingShared"
            isStatic = true
        }
    }
    // JVM target for the shared tick/gate/decode unit tests (commonTest runs
    // on the JVM on any host — the iOS targets need Xcode/macOS). Production
    // iOS builds are unaffected; the JVM actuals stub BLE (never used in tests).
    jvm()

    jvmToolchain(21)

    sourceSets {
        val commonMain by getting {
            dependencies {
                // OFFICIAL SDK verbatim — same wire-protocol code the Android app uses.
                implementation("org.meshtastic:sdk-core:0.2.0")
                implementation("org.meshtastic:sdk-transport-ble:0.2.0")
                implementation("org.meshtastic:sdk-storage-sqldelight:0.2.0")
                implementation("com.juul.kable:kable-core:0.42.0")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
