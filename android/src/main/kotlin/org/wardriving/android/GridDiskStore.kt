// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Disk cache for the last-known grid (t_456ff4ce).
 *
 * Constraint (Gregory 2026-11-09): a pull from the server shouldn't be strictly
 * necessary to SHOW the last known grid state, but server truth stays the only
 * source of grid UPDATES. So this store only ever holds a VERBATIM copy of a
 * successful `/api/grid` response array — it never synthesizes or extends rows,
 * and every successful fetch replaces the file whole.
 *
 * File contract (shared with iOS, GATES.grid-persistence.md):
 *   <dir>/grid-cache-<sha256hex(serverBase)[0:16]>.json
 *   {"savedTsMs": <long>, "serverUrl": "<base>", "grid": <verbatim array>}
 *
 * Writes are atomic (tmp + rename; a stale tmp from a killed process is deleted
 * before writing). Anything missing, unreadable, unparseable or written for a
 * different server reads back as null — a corrupt cache is treated as absent,
 * never a crash.
 *
 * Deliberately free of android.* imports (takes the dir as a java.io.File) so
 * plain JVM unit tests exercise it without Robolectric.
 */
class GridDiskStore(private val dir: File) {

    /** Per-server cache file: grid-cache-<first 16 sha256 hex chars of the base>.json */
    private fun fileFor(serverBase: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(serverBase.toByteArray(Charsets.UTF_8))
        val sha16 = digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
        return File(dir, "grid-cache-$sha16.json")
    }

    /**
     * Persist [bodyJson] (the verbatim `/api/grid?size=300` array text from a
     * SUCCESSFUL fetch) for [serverBase]. Returns false on any I/O failure or
     * when the body isn't a JSON array — a bad body must never poison the cache.
     */
    fun save(bodyJson: String, serverBase: String): Boolean = try {
        if (serverBase.isEmpty()) false
        else {
            // Parsing through JSONArray proves it is the server array; put/toString
            // then embeds the rows verbatim (values untouched).
            val grid = JSONArray(bodyJson)
            val wrapped = JSONObject()
                .put("savedTsMs", System.currentTimeMillis())
                .put("serverUrl", serverBase)
                .put("grid", grid)
                .toString()
            val target = fileFor(serverBase)
            dir.mkdirs()
            val tmp = File(dir, target.name + ".tmp")
            tmp.delete() // stale tmp from a previous crashed write
            tmp.writeText(wrapped)
            // Atomic replace: rename overwrites on Linux/Android; the
            // delete+rename fallback covers filesystems that refuse otherwise.
            val moved = tmp.renameTo(target) || (target.delete() && tmp.renameTo(target))
            tmp.delete()
            moved
        }
    } catch (e: Exception) {
        false
    }

    /**
     * The cached grid rows text (verbatim array) + saved timestamp for
     * [serverBase], or null when the file is missing, corrupt, or belongs to a
     * different server base.
     */
    fun load(serverBase: String): Pair<String, Long>? = try {
        val f = fileFor(serverBase)
        if (!f.isFile) null
        else {
            val obj = JSONObject(f.readText())
            if (obj.optString("serverUrl", "") != serverBase) null
            else {
                val grid = obj.optJSONArray("grid")
                if (grid == null) null
                else grid.toString() to obj.optLong("savedTsMs", 0L)
            }
        }
    } catch (e: Exception) {
        null
    }
}
