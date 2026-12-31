// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
plugins {
    kotlin("jvm") version "2.4.10"
}

repositories {
    // WARDRIVING-FORK (2026-12-15, gates/android-seed-fix-2026-12-14/): this
    // module declares its OWN repositories block, which OVERRIDES the root
    // settings.gradle.kts dependencyResolutionManagement (Gradle
    // PREFER_PROJECT default) — the root mavenLocal() line never reached here,
    // so :core:test resolved UPSTREAM sdk-core and SeedGateReproTest went red
    // (HandshakeTimeout(SeedingSession) = the fork-missing alarm, working as
    // designed). mavenLocal() FIRST so the patched sdk-core 0.2.0 (published
    // per scratch/fork_publish.sh) wins over Maven Central for the JVM target
    // too. Harmless with no org.meshtastic artifacts in ~/.m2: falls through
    // to central exactly as before. Dependency declarations stay 0.2.0.
    mavenLocal()
    mavenCentral()
}

dependencies {
    // Released Meshtastic SDK — the wire protocol (GATE-A): handshake, NodeDB,
    // ACK correlation, channel decryption. We do NOT re-port GATT/protobuf.
    implementation("org.meshtastic:sdk-core:0.2.0")

    // kotlinx-coroutines for the SDK flows + our channel-wait poll (delay()).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    // kotlinx-coroutines flows on the TEST classpath (the FakeRadioTransport's
    // StateFlow/emptyFlow come from here; transitive via sdk-core but declared
    // explicitly so the fake doesn't silently depend on the SDK's own deps).
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    // SDK's OWN testing harness: FakeRadioTransport(autoHandshake=true) completes
    // the real two-stage handshake without a radio, so the bridge test drives the
    // actual SDK connect path (stronger than a hand-rolled in-memory transport).
    testImplementation("org.meshtastic:sdk-testing:0.2.0")

    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // SmartPingDriftTest reads the ios/shared copies as text from outside
    // this module; declare them as inputs so editing them re-runs :core:test
    // instead of hitting Gradle's UP-TO-DATE cache.
    inputs.files(
        file("../ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartPing.kt"),
        file("../ios/shared/src/commonMain/kotlin/org/wardriving/shared/SmartBackoff.kt"),
    )
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
        showStackTraces = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}