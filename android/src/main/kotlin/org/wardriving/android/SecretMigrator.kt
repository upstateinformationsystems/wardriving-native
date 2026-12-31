// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

/**
 * Minimal key-value seam so the migration below is a PURE function —
 * testable on the JVM without Robolectric or an Android instrumentation.
 * SharedPreferences and EncryptedSharedPreferences both wrap trivially.
 */
interface KeyValueStore {
    /** Null when the key is absent. */
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** Outcome of one migration attempt — useful for logging and tests. */
enum class MigrationResult {
    /** Copied plaintext → encrypted, read-back confirmed, plaintext deleted. */
    MIGRATED,

    /** Encrypted store already holds the value; nothing to do (or plaintext repaired). */
    ALREADY_MIGRATED,

    /** Plaintext key absent — fresh install, nothing to move. */
    NOTHING_TO_MIGRATE,

    /** Encrypted read-back did not match what we wrote — plaintext kept on purpose. */
    READBACK_FAILED,
}

/**
 * One-shot migration of the per-server credentials blob (serversJson) from
 * plain SharedPreferences into the encrypted store (defense-in-depth, per
 * Gregory 2026-11). Rules:
 *
 *  - Idempotent: re-running after a successful migration is a no-op.
 *  - Crash-safe (no data loss if the process dies mid-write): the encrypted
 *    copy is written and READ BACK-CONFIRMED before the plaintext key is
 *    removed. If the process dies between write and delete, the next run
 *    sees the encrypted value already present and just repairs by deleting
 *    the leftover plaintext.
 *  - The encrypted store is canonical once it holds any value — a plaintext
 *    copy is never allowed to shadow it.
 *
 * Pure Kotlin: no Android imports, so [SecretMigratorTest] runs on plain JVM.
 */
object SecretMigrator {

    /** The secret blob key migrated out of plain prefs (same key name both sides). */
    const val KEY_SERVERS = "serversJson"

    fun migrateServers(plain: KeyValueStore, encrypted: KeyValueStore): MigrationResult {
        val target = encrypted.getString(KEY_SERVERS)
        val legacy = plain.getString(KEY_SERVERS)

        if (target != null) {
            // Encrypted store already authoritative. If plaintext survived a
            // crash between write and delete, scrub it now (repair pass).
            if (legacy != null) plain.remove(KEY_SERVERS)
            return MigrationResult.ALREADY_MIGRATED
        }
        if (legacy == null) return MigrationResult.NOTHING_TO_MIGRATE

        // Write encrypted FIRST, confirm by reading back, only then delete.
        encrypted.putString(KEY_SERVERS, legacy)
        if (encrypted.getString(KEY_SERVERS) != legacy) {
            // Do NOT delete the plaintext — we cannot prove the copy landed.
            return MigrationResult.READBACK_FAILED
        }
        plain.remove(KEY_SERVERS)
        return MigrationResult.MIGRATED
    }
}
