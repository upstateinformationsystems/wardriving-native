// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM tests for the last-known-grid disk cache (t_456ff4ce). Runs on a plain
 * temp dir — GridDiskStore has no android.* imports, and real org.json comes
 * from the testImplementation dependency (android.jar ships stubs).
 */
class GridDiskStoreTest {

    private val serverA = "https://a.wardriving.example"
    private val serverB = "https://b.wardriving.example"
    private val rows = """[{"lat":1.5,"lon":103.8,"status":2,"nodes":3},{"lat":1.6,"lon":103.9,"status":1}]"""

    private fun freshDir() = createTempDir("grid-test-")

    @Test fun roundtripPreservesRowsAndTs() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        val loaded = store.load(serverA)
        assertNotNull("load must return the cached rows", loaded)
        // Rows come back with the same parsed content (verbatim values).
        assertEquals(org.json.JSONArray(rows).toString(), loaded!!.first)
        assertTrue("savedTsMs must be a real timestamp", loaded.second in 1..System.currentTimeMillis())
    }

    @Test fun missingFileLoadsNull() {
        assertNull(GridDiskStore(freshDir()).load(serverA))
    }

    @Test fun corruptFileLoadsNullNeverCrashes() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        // Find the single cache file and smash its bytes.
        val cache = dir.listFiles()!!.single { it.name.startsWith("grid-cache-") }
        cache.writeText("{not json at all")
        assertNull(store.load(serverA))
    }

    @Test fun wrongShapeJsonLoadsNull() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        val cache = dir.listFiles()!!.single { it.name.startsWith("grid-cache-") }
        cache.writeText("""{"savedTsMs":1,"serverUrl":"$serverA","grid":"not-an-array"}""")
        assertNull(store.load(serverA))
    }

    @Test fun serverUrlMismatchLoadsNull() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        // Same file, different base key → sha16 key differs → absent → null.
        assertNull(store.load(serverB))
        // Key collision scenario impossible by construction, but a file whose
        // embedded serverUrl lies must also refuse to load for its own key:
        val cache = dir.listFiles()!!.single { it.name.startsWith("grid-cache-") }
        cache.writeText("""{"savedTsMs":1,"serverUrl":"https://evil.example","grid":$rows}""")
        assertNull(store.load(serverA))
    }

    @Test fun perServerIsolationTwoKeys() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        val rowsB = """[{"lat":9.9,"lon":9.9,"status":3}]"""
        assertTrue(store.save(rows, serverA))
        assertTrue(store.save(rowsB, serverB))
        val caches = dir.listFiles()!!.filter { it.name.startsWith("grid-cache-") && it.name.endsWith(".json") }
        assertEquals("one file per server base", 2, caches.size)
        assertEquals(org.json.JSONArray(rows).toString(), store.load(serverA)!!.first)
        assertEquals(org.json.JSONArray(rowsB).toString(), store.load(serverB)!!.first)
    }

    @Test fun successfulSaveLeavesNoTmpFile() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        val rowsB = """[{"lat":9.9,"lon":9.9,"status":3}]"""
        assertTrue(store.save(rows, serverA))
        // Overwrite path too (rename-over-existing must still clean up).
        assertTrue(store.save(rowsB, serverA))
        assertTrue("no .tmp may survive a save",
            dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        assertEquals(org.json.JSONArray(rowsB).toString(), store.load(serverA)!!.first)
    }

    @Test fun staleTmpFromCrashedWriteIsDiscarded() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        // Simulate a crashed second write for THIS server: its tmp lingers.
        val cache = dir.listFiles()!!.single { it.name.startsWith("grid-cache-") && it.name.endsWith(".json") }
        File(dir, cache.name + ".tmp").writeText("garbage")
        assertTrue(store.save("""[{"lat":9.9,"lon":9.9,"status":3}]""", serverA))
        assertTrue("the stale same-key tmp must be gone",
            dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        assertNotNull(store.load(serverA))
    }

    @Test fun nonArrayBodyIsRefused() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertFalse("an error object must never enter the cache",
            store.save("""{"ok":false,"error":"bad filter"}""", serverA))
        assertNull(store.load(serverA))
    }

    @Test fun savedTsMsIsPreservedAcrossReread() {
        val dir = freshDir()
        val store = GridDiskStore(dir)
        assertTrue(store.save(rows, serverA))
        val first = store.load(serverA)!!
        val second = store.load(serverA)!!
        assertEquals("ts must not change between loads", first.second, second.second)
    }

    @Suppress("DEPRECATION") // createTempDir is fine for a JVM test sandbox
    private fun createTempDir(prefix: String): File =
        java.nio.file.Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }
}
