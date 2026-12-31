// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.wardriving.core.net.UpdateInfo
import org.json.JSONArray
import org.json.JSONObject
import org.wardriving.core.LadderOrder
import org.wardriving.core.net.GridCell
import org.wardriving.core.net.Ladder
import org.wardriving.core.net.PendingReports
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * REST client for the wardriving server — HttpURLConnection + org.json only (no
 * OkHttp dependency). Endpoints match the web client exactly:
 *
 *   GET  /api/grid?size=300   → JSON array of cells (NOT an object; a JSON error
 *                               object means a bad filter → surface, don't crash)
 *   GET  /api/ladder          → {"name","order":[statuses low→high],"green_set":[..]}
 *   GET  /api/leaderboards    → per-node metric boards (explored/confirmed/recon)
 *   POST /api/report          → X-API-Key auth; 200 ok / 400 permanent / 401,429,5xx retry
 */
class ServerApi(private val settings: Settings) {

    /** [rawArray] = the trimmed verbatim response text on success — the disk
     *  cache (GridDiskStore) stores exactly what the server sent (t_456ff4ce). */
    /** What kind of response a grid fetch produced (t_4665d77a). */
    enum class GridKind { FULL, DELTA, NOT_MODIFIED }

    data class GridResult(
        val cells: List<GridCell>,
        val error: String?,
        val rawArray: String? = null,
        val kind: GridKind = GridKind.FULL,
        val etag: String? = null,
    )

    /**
     * Fetch the coverage grid. [sinceMs] > 0 sends `?since=` (delta: only
     * cells with new dots — the caller upserts, never replaces);
     * [ifNoneMatch] sends the stored ETag and a 304 returns
     * [GridKind.NOT_MODIFIED] with no cells. Full fetches (backstop) pass
     * neither.
     */
    suspend fun fetchGrid(size: Int = 300, consumedHops: Int? = null,
                          sinceMs: Long = 0L, ifNoneMatch: String? = null): GridResult = withContext(Dispatchers.IO) {
        val hopsQ = if (consumedHops != null) "&consumed_hops=$consumedHops" else ""
        val sinceQ = if (sinceMs > 0) "&since=$sinceMs" else ""
        val conn = open("/api/grid?size=$size$hopsQ$sinceQ", "GET") ?: return@withContext GridResult(emptyList(), "network")
        if (!ifNoneMatch.isNullOrEmpty()) conn.setRequestProperty("If-None-Match", ifNoneMatch)
        try {
            val code = conn.responseCode
            if (code == 304) {
                return@withContext GridResult(emptyList(), null, kind = GridKind.NOT_MODIFIED, etag = conn.getHeaderField("ETag"))
            }
            val body = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                // JSON error object ({"ok":false,"error":...}) → bad filter, not a crash
                val err = runCatching { JSONObject(trimmed).optString("error") }.getOrNull()
                return@withContext GridResult(emptyList(), err ?: "grid error")
            }
            val arr = JSONArray(trimmed)
            val cells = ArrayList<GridCell>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val map = HashMap<String, Any?>(obj.length())
                for (k in obj.keys()) map[k] = obj.opt(k)
                GridCell.fromMap(map)?.let { cells.add(it) }
            }
            GridResult(cells, null, rawArray = trimmed,
                kind = if (sinceMs > 0) GridKind.DELTA else GridKind.FULL,
                etag = conn.getHeaderField("ETag"))
        } catch (e: Exception) {
            GridResult(emptyList(), e.message ?: "grid failed")
        } finally {
            conn.disconnect()
        }
    }

    /** Fetch mesh nodes with positions — GET /api/nodes (map badges). */
    suspend fun fetchNodes(): List<org.wardriving.core.net.MeshNode> = withContext(Dispatchers.IO) {
        val conn = open("/api/nodes", "GET") ?: return@withContext emptyList()
        try {
            val body = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val arr = JSONArray(body)
            val out = ArrayList<org.wardriving.core.net.MeshNode>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val map = HashMap<String, Any?>(obj.length())
                for (k in obj.keys()) {
                    map[k] = if (obj.isNull(k)) null else obj.opt(k)
                }
                org.wardriving.core.net.MeshNode.fromMap(map)?.let { out.add(it) }
            }
            out
        } catch (e: Exception) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetch the server-authoritative ladder (never hard-code order/green set).
     * Tri-state: returns the validated [LadderOrder] on a 2xx, non-empty,
     * well-formed payload; **null** on transport error, non-2xx, empty body,
     * undecodable JSON, or a payload failing [Ladder.parse] validation. Null
     * means "keep the last-good ladder" — callers must never assign a fallback
     * (LADDER_REFRESH_POLICY.md §3: a failure must not blank the map).
     */
    suspend fun fetchLadder(): LadderOrder? = withContext(Dispatchers.IO) {
        val conn = open("/api/ladder", "GET") ?: return@withContext null
        try {
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            if (body.isBlank()) return@withContext null
            val obj = JSONObject(body)
            // Raw values, not optInt coercion: strings/doubles must reach
            // Ladder.parse and be rejected, not silently converted or dropped.
            fun rawArray(key: String): List<Any?>? {
                if (obj.isNull(key)) return null
                val a = obj.optJSONArray(key) ?: return null
                return (0 until a.length()).map { if (a.isNull(it)) null else a.get(it) }
            }
            val name = if (obj.isNull("name")) null else obj.optString("name").takeIf { it.isNotEmpty() }
            Ladder.parse(name, rawArray("order"), rawArray("green_set"))
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Fetch the server's ambient noise-floor summary + recent series (F2). */
    data class NoiseInfo(
        val baselineDbm: Double?,
        val latestDbm: Double?,
        val count: Int,
        val latestTs: Long?,
        val recent: List<Double>,   // last readings, oldest → newest
    )

    suspend fun fetchNoise(): NoiseInfo? = withContext(Dispatchers.IO) {
        val conn = open("/api/noise", "GET") ?: return@withContext null
        try {
            if (conn.responseCode != 200) return@withContext null
            val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val summary = obj.optJSONObject("summary")
            val readings = obj.optJSONArray("readings")
            val recent = ArrayList<Double>(readings?.length() ?: 0)
            if (readings != null) {
                val start = Math.max(0, readings.length() - 120)
                for (i in start until readings.length()) recent.add(readings.optJSONObject(i)?.optDouble("dbm", Double.NaN) ?: Double.NaN)
            }
            NoiseInfo(
                baselineDbm = summary?.optDouble("baseline_dbm", Double.NaN)?.takeIf { !it.isNaN() },
                latestDbm = summary?.optDouble("latest_dbm", Double.NaN)?.takeIf { !it.isNaN() },
                count = summary?.optInt("count", 0) ?: 0,
                latestTs = if (summary?.has("latest_ts") == true) summary.optLong("latest_ts") else null,
                recent = recent.filter { !it.isNaN() },
            )
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Per-node metric leaderboards — GET /api/leaderboards?me=&size=.
     *
     * `me` is the paired node number (preferred) or the server-issued client_id
     * (the server resolves a client_id to the node that client reports for most);
     * null/blank omits it and the boards come back without a "you" row.
     * The server already encodes the display rule (top-5 vs top-4 + trailing You),
     * so rows render in order, verbatim — never invented numbers.
     */
    data class LeaderRow(val rank: Int?, val node: Long, val name: String, val value: Int, val you: Boolean)
    data class YouStat(val present: Boolean, val rank: Int?, val value: Int)
    data class LeaderBoard(
        val title: String,
        val unit: String,
        val totalParticipants: Int,
        val you: YouStat,
        val rows: List<LeaderRow>,
    )
    data class LeaderboardResult(val boards: List<LeaderBoard>, val error: String?)

    suspend fun fetchLeaderboards(me: String?, size: Int = 300): LeaderboardResult = withContext(Dispatchers.IO) {
        val meQ = if (!me.isNullOrBlank())
            "&me=" + java.net.URLEncoder.encode(me, "UTF-8") else ""
        val conn = open("/api/leaderboards?size=$size$meQ", "GET")
            ?: return@withContext LeaderboardResult(emptyList(), "network")
        try {
            if (conn.responseCode != 200)
                return@withContext LeaderboardResult(emptyList(), "http ${conn.responseCode}")
            val obj = JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
            if (!obj.optBoolean("ok", false))
                return@withContext LeaderboardResult(emptyList(), obj.optString("error", "leaderboards error"))
            val boards = obj.optJSONObject("boards")
                ?: return@withContext LeaderboardResult(emptyList(), "no boards")
            // Fixed order (known keys first); unknown future boards are ignored
            // so a server-side addition can't scramble this client.
            val out = ArrayList<LeaderBoard>(3)
            for (key in listOf("explored", "confirmed", "recon")) {
                boards.optJSONObject(key)?.let { out.add(parseBoard(it)) }
            }
            if (out.isEmpty()) LeaderboardResult(emptyList(), "no boards")
            else LeaderboardResult(out, null)
        } catch (e: Exception) {
            LeaderboardResult(emptyList(), e.message ?: "leaderboards failed")
        } finally {
            conn.disconnect()
        }
    }

    private fun parseBoard(b: JSONObject): LeaderBoard {
        val youObj = b.optJSONObject("you")
        val rowsArr = b.optJSONArray("rows")
        val rows = ArrayList<LeaderRow>(rowsArr?.length() ?: 0)
        if (rowsArr != null) {
            for (i in 0 until rowsArr.length()) {
                val r = rowsArr.optJSONObject(i) ?: continue
                rows.add(
                    LeaderRow(
                        rank = if (r.isNull("rank")) null else r.optInt("rank"),
                        node = r.optLong("node"),
                        name = r.optString("name"),
                        value = r.optInt("value"),
                        you = r.optBoolean("you"),
                    ),
                )
            }
        }
        return LeaderBoard(
            title = b.optString("title", b.optString("metric", "Board")),
            unit = b.optString("unit", ""),
            totalParticipants = b.optInt("total_participants", 0),
            you = YouStat(
                present = youObj?.optBoolean("present", false) ?: false,
                rank = if (youObj != null && !youObj.isNull("rank")) youObj.optInt("rank") else null,
                value = youObj?.optInt("value", 0) ?: 0,
            ),
            rows = rows,
        )
    }

    /**
     * POST one report. Returns the queue classification so the caller can keep or
     * drop the entry (web client semantics: 401/429/5xx retry, 400 drop).
     */
    suspend fun postReport(payload: Map<String, Any?>): Pair<PendingReports.SendResult, Int> =
        withContext(Dispatchers.IO) {
            val conn = open("/api/report", "POST")
                ?: return@withContext (PendingReports.SendResult.RETRY to 0)
            try {
                val body = JSONObject(payload).toString()
                conn.outputStream.use { it.write(body.toByteArray()) }
                val status = conn.responseCode
                // read the response body (drains the connection) BEFORE classifying
                val respBody = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (status == 200) {
                    val ok = runCatching { JSONObject(respBody).optBoolean("ok") }.getOrDefault(true)
                    if (ok) PendingReports.SendResult.OK to status
                    else PendingReports.SendResult.PERMANENT to status
                } else {
                    PendingReports.classify(status, networkFailed = false) to status
                }
            } catch (e: Exception) {
                PendingReports.SendResult.RETRY to 0
            } finally {
                conn.disconnect()
            }
        }

    /**
     * GUID v2 (dev tree 2026-11-28, board t_db1a19b3): register guid->coords on
     * the INTERNET path ONLY, BEFORE the radio ping. Returns the server's acked
     * id list — a non-null list containing "guid:<guid>" is the sole permission
     * for that guid to go on air (fail-closed at the sender). Coordinates never
     * travel on the mesh; only `2|<guid>` does.
     */
    suspend fun registerSurveyGuid(guid: String, lat: Double, lon: Double): List<String>? =
        postDots("guid-v2", listOf(mapOf(
            "dot_id" to "guid:$guid",
            "kind" to "guid",
            "ts" to System.currentTimeMillis(),
            "lat" to lat,
            "lon" to lon,
            "guid" to guid,
        )))

    /**
     * POST a dot-archive batch (`/api/dots`). Returns the server's acked id list
     * — the ONLY trim frontier (the client infers nothing else) — or null when
     * the send is retryable. Wire rows come from DotSyncSpool.batch().
     */
    suspend fun postDots(session: String?, rows: List<Map<String, Any?>>): List<String>? =
        withContext(Dispatchers.IO) {
            val conn = open("/api/dots", "POST") ?: return@withContext null
            try {
                val body = JSONObject(
                    mapOf("session" to session, "dots" to rows.filterNotNull()),
                ).toString()
                conn.outputStream.use { it.write(body.toByteArray()) }
                val status = conn.responseCode
                val respBody = (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (status == 401) {
                    // Server wants a key we don't have (server switch, revoked
                    // creds): self-heal + reissue, exactly like the report path.
                    settings.removeCreds(settings.serverBase)
                    registerClient("wardriving-android")
                    return@withContext null
                }
                if (status !in 200..299) return@withContext null
                val acked = JSONObject(respBody).optJSONArray("acked") ?: return@withContext null
                (0 until acked.length()).map { acked.getString(it) }
            } catch (e: Exception) {
                android.util.Log.w("WardrivingFGS", "dots: ${e.message}")
                null
            } finally {
                conn.disconnect()
            }
        }

    /**
     * Server-side session lifecycle (iOS parity: SurveyController.swift
     * startSessionIfNeeded/closeSessionNow, parity-delta scan 2026-12-05 HIGH).
     *
     * Without these, an Android survey run never creates a ward_sessions row —
     * inconsistent server communication vs web (/sessions/start app.js:4285) and
     * iOS (/api/sessions/start SurveyController.swift:1582). The server's 30-min
     * TTL is the backstop when a close is lost (force-stop, crash).
     *
     * start: fire-and-forget at runtime start / server-switch resume; 60-s
     * cooldown so OFF/ON toggles can't spam it (iOS lastSessionStartAt parity).
     * end: best-effort synchronous-ish close on service destroy / server switch.
     * Both never throw — a session bookkeeping failure must not disturb the
     * survey loop (same contract as fetchVersion below).
     */
    private var lastSessionStartAt = 0L

    suspend fun startSession(name: String): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now - lastSessionStartAt < 60_000) return@withContext false
        lastSessionStartAt = now
        val conn = open("/api/sessions/start", "POST") ?: return@withContext false
        try {
            conn.outputStream.use {
                it.write(JSONObject(mapOf("name" to name)).toString().toByteArray())
            }
            val status = conn.responseCode
            // drain the response body (connection reuse + honest verdict)
            (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }
            status in 200..299
        } catch (e: Exception) {
            android.util.Log.w("WardrivingFGS", "session start: ${e.message}")
            false
        } finally {
            conn.disconnect()
        }
    }

    suspend fun endSession(reason: String): Boolean = withContext(Dispatchers.IO) {
        val conn = open("/api/sessions/end", "POST") ?: return@withContext false
        try {
            conn.outputStream.use {
                it.write(JSONObject(mapOf("name" to "android-$reason")).toString().toByteArray())
            }
            val status = conn.responseCode
            (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }
            status in 200..299
        } catch (e: Exception) {
            android.util.Log.w("WardrivingFGS", "session end: ${e.message}")
            false
        } finally {
            conn.disconnect()
        }
    }

    /**
     * The server's release manifest (`/client/version.json`), or null when the
     * server is unreachable or the manifest is unusable.
     *
     * Never throws: an update check must never disturb the survey loop, and a
     * phone out of tailnet range simply sees no update.
     */
    suspend fun fetchVersion(): UpdateInfo? = withContext(Dispatchers.IO) {
        val conn = open("/client/version.json", "GET") ?: return@withContext null
        try {
            conn.setRequestProperty("Cache-Control", "no-store")
            if (conn.responseCode != 200) return@withContext null
            parseVersion(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Mint a client key from the server (POST /api/register).
     *
     * The server issues a client_id + secret with no admin key and (by default) no
     * invite — so a user who connects a radio never has to be handed a secret by
     * hand. Returns (client_id, secret) or null when the server refuses/is offline.
     */
    suspend fun registerClient(name: String): Pair<String, String>? =
        registerAt(settings.serverBase, name)

    /**
     * GET /api/health, unauthenticated (the web client hits it bare,
     * app.js:523). P20: the body carries `ws_port` — the real WS port for
     * direct-http servers, where the REST port does NOT serve /ws.
     * Null = unreachable/bad body (caller keeps the same-origin fallback).
     */
    suspend fun fetchHealth(): org.json.JSONObject? = withContext(Dispatchers.IO) {
        val conn = open("/api/health", "GET") ?: return@withContext null
        try {
            if (conn.responseCode !in 200..299) return@withContext null
            org.json.JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Validate the stored key with zero side effects (GET /api/auth/check). */
    suspend fun checkKey(): Boolean = withContext(Dispatchers.IO) {
        val conn = open("/api/auth/check", "GET") ?: return@withContext false
        try {
            if (conn.responseCode !in 200..299) return@withContext false
            org.json.JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                .optBoolean("ok", false)
        } catch (e: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    private fun parseVersion(body: String): UpdateInfo? = try {
        val o = org.json.JSONObject(body)
        UpdateInfo(
            versionCode = o.optInt("versionCode", 0),
            versionName = o.optString("versionName", ""),
            url = o.optString("url", ""),
            sha256 = o.optString("sha256", "").ifBlank { null },
            notes = o.optString("notes", "").ifBlank { null },
            minVersionCode = o.optInt("minVersionCode", 0),
        )
    } catch (e: Exception) {
        null
    }

    // ── multi-region discovery (contract v1 §8: public, callable on ANY host) ──

    data class HelloInfo(
        val regionCode: String,
        val regionName: String,
        val version: String,
        val cellSize: Double,
        val gridRefLat: Double,
        val registration: String,
    )

    /**
     * GET {base}/api/hello — a server announces itself: region identity +
     * grid params. null = unreachable or refused (ok != true is a refusal).
     */
    suspend fun fetchHello(baseUrl: String): HelloInfo? = withContext(Dispatchers.IO) {
        val conn = openPublic(baseUrl.trimEnd('/') + "/api/hello", "GET") ?: return@withContext null
        try {
            if (conn.responseCode != 200) return@withContext null
            val o = JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
            if (!o.optBoolean("ok", false)) return@withContext null
            HelloInfo(
                regionCode = o.optString("region_code", ""),
                regionName = o.optString("region_name", ""),
                version = o.optString("version", ""),
                cellSize = o.optDouble("cell_size", Double.NaN),
                gridRefLat = o.optDouble("grid_ref_lat", Double.NaN),
                registration = o.optString("registration", "open"),
            )
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    data class DirectoryServer(val iata: String, val name: String, val url: String, val note: String)

    /** GET the server directory (directoryUrl) → servers[]; empty on any failure. */
    suspend fun fetchDirectory(directoryUrl: String): List<DirectoryServer> = withContext(Dispatchers.IO) {
        val conn = openPublic(directoryUrl, "GET") ?: return@withContext emptyList()
        try {
            if (conn.responseCode != 200) return@withContext emptyList()
            parseDirectory(conn.inputStream.bufferedReader().use(BufferedReader::readText))
        } catch (e: Exception) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    /** Parse a {ok, servers:[{iata,name,url,note?}]} body (live fetch OR bundled snapshot). */
    fun parseDirectory(body: String): List<DirectoryServer> = try {
        val arr = JSONObject(body).optJSONArray("servers") ?: JSONArray()
        ArrayList<DirectoryServer>(arr.length()).apply {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val url = s.optString("url", "").trim()
                if (url.isBlank()) continue
                add(
                    DirectoryServer(
                        iata = s.optString("iata", ""),
                        name = s.optString("name", ""),
                        url = url,
                        note = s.optString("note", ""),
                    ),
                )
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Mint a key against an ARBITRARY base (the picker validates a URL
     * before it becomes serverBase, so this bypasses open()).
     */
    suspend fun registerAt(baseUrl: String, name: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val conn = openPublic(baseUrl.trimEnd('/') + "/api/register", "POST")
                ?: return@withContext null
            try {
                val body = JSONObject().put("name", name).toString()
                conn.outputStream.use { it.write(body.toByteArray()) }
                if (conn.responseCode !in 200..299) return@withContext null
                val resp = JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
                val secret = resp.optString("secret", "")
                if (secret.isBlank()) return@withContext null
                resp.optString("client_id", "") to secret
            } catch (e: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

    /**
     * Connection to a FULL url WITHOUT the API key: hello/directory/register run
     * against candidate hosts, and the current server's secret must never be
     * sent to another host (per-server credentials, contract §8).
     */
    private fun openPublic(fullUrl: String, method: String): HttpURLConnection? {
        return try {
            (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
                if (method == "POST") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun open(path: String, method: String): HttpURLConnection? {
        return try {
            val url = URL(settings.serverBase + path)
            (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
                if (method == "POST") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val key = settings.credsFor(settings.serverBase)?.secret ?: ""
                if (key.isNotBlank()) setRequestProperty("X-API-Key", key)
                // Dots/sessions key on the HEADER client id (iOS lesson 2026-11-25:
                // reports carry client_id in the body, /api/dots does not) — must
                // ride every authenticated POST or rows archive as 'anonymous'.
                val cid = settings.credsFor(settings.serverBase)?.clientId ?: ""
                if (cid.isNotBlank()) setRequestProperty("X-Client-Id", cid)
            }
        } catch (e: Exception) {
            null
        }
    }
}