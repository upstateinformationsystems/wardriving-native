// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the one-shot plaintext → EncryptedSharedPreferences
 * migration of serversJson (no Robolectric: the migrator only sees the
 * [KeyValueStore] seam).
 */
class SecretMigratorTest {

    private class FakeStore : KeyValueStore {
        val map = mutableMapOf<String, String?>()
        var failReadBack = false
        override fun getString(key: String): String? =
            if (failReadBack && map.containsKey(key)) map[key] + "CORRUPT" else map[key]
        override fun putString(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private val blob = """{"https://buf.example":{"clientId":"c1","secret":"s3cr3t","regionCode":"BUF"}}"""

    @Test fun migratesCopiesValueAndDeletesPlaintext() {
        val plain = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }
        val enc = FakeStore()

        assertEquals(MigrationResult.MIGRATED, SecretMigrator.migrateServers(plain, enc))
        assertEquals(blob, enc.map[SecretMigrator.KEY_SERVERS])
        assertNull(plain.map[SecretMigrator.KEY_SERVERS], "plaintext must be deleted after confirmed copy")
    }

    @Test fun idempotentSecondRunIsNoOp() {
        val plain = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }
        val enc = FakeStore()
        SecretMigrator.migrateServers(plain, enc)

        val result = SecretMigrator.migrateServers(plain, enc)
        assertEquals(MigrationResult.ALREADY_MIGRATED, result)
        assertEquals(blob, enc.map[SecretMigrator.KEY_SERVERS])
    }

    @Test fun freshInstallNothingToMigrate() {
        val plain = FakeStore()
        val enc = FakeStore()
        assertEquals(MigrationResult.NOTHING_TO_MIGRATE, SecretMigrator.migrateServers(plain, enc))
        assertFalse(SecretMigrator.KEY_SERVERS in enc.map, "must not write an empty encrypted entry")
    }

    @Test fun crashBetweenWriteAndDeleteIsRepaired() {
        // Simulate a process death right after the encrypted write: plaintext
        // still holds the blob, encrypted already has it.
        val plain = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }
        val enc = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }

        assertEquals(MigrationResult.ALREADY_MIGRATED, SecretMigrator.migrateServers(plain, enc))
        assertNull(plain.map[SecretMigrator.KEY_SERVERS], "leftover plaintext must be scrubbed on repair")
        assertEquals(blob, enc.map[SecretMigrator.KEY_SERVERS])
    }

    @Test fun readBackMismatchKeepsPlaintext() {
        val plain = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }
        val enc = FakeStore().apply { failReadBack = true }

        assertEquals(MigrationResult.READBACK_FAILED, SecretMigrator.migrateServers(plain, enc))
        assertEquals(blob, plain.map[SecretMigrator.KEY_SERVERS], "plaintext kept when copy unconfirmed")
        assertTrue(SecretMigrator.KEY_SERVERS in enc.map, "encrypted write is left in place for next-run repair")
    }

    @Test fun encryptedValueIsCanonicalOverStalePlaintext() {
        // After migration the encrypted store is authoritative; a stale
        // plaintext copy (e.g. restored backup) is scrubbed, never restored.
        val stale = """{"stale":{}}"""
        val plain = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = stale }
        val enc = FakeStore().apply { map[SecretMigrator.KEY_SERVERS] = blob }

        assertEquals(MigrationResult.ALREADY_MIGRATED, SecretMigrator.migrateServers(plain, enc))
        assertEquals(blob, enc.map[SecretMigrator.KEY_SERVERS])
        assertNull(plain.map[SecretMigrator.KEY_SERVERS])
    }
}
