// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.meshtastic.sdk.asText
import org.wardriving.core.Cell
import org.wardriving.core.ChannelUtilizationGate
import org.wardriving.core.net.GridCell
import org.wardriving.core.GridIndex
import org.wardriving.core.GridSyncState
import org.wardriving.core.GridMath
import org.wardriving.core.GridRow
import org.wardriving.core.SmartBackoff
import org.wardriving.core.SmartCells
import org.wardriving.core.SmartPing
import org.wardriving.core.DotSkip
import org.wardriving.core.PingDecision
import org.wardriving.core.PingDecisionInput
import org.wardriving.core.SurveyEngine
import org.wardriving.core.SurveyMode
import org.wardriving.core.UtilizationGateState
import org.wardriving.core.net.DotKind
import org.wardriving.core.net.Ladder
import org.wardriving.core.net.LiveGates
import org.wardriving.core.net.NodeIds
import org.wardriving.core.net.PendingReports
import org.wardriving.core.net.DotSyncSpool
import org.wardriving.core.net.SessionDot
import org.wardriving.core.net.SessionDots

/**
 * The foreground service — the whole survey runtime, alive off-screen (the thing
 * the PWA cannot do).
 *
 * Ports the web client's runtime loop faithfully:
 *  - `smartTick()` — gate → 3×3 context → backoff → [SmartPing.decide] → ping or
 *    skip-dot (black covered / white congested / pink other), with the one-shot
 *    session-start re-prove and rank-progress ladder stepping;
 *  - survey arm/ticker (Active mode only; Passive never auto-sends);
 *  - grid polling (/api/grid) → LiveState + GridIndex, ladder from /api/ladder;
 *  - session dots (gray → acked/heard/timeout, skip dots);
 *  - offline report queue flush (/api/report, 60 s), used only when the user
 *    enables "report over internet" in Settings.
 */
class SurveyForegroundService : Service() {

    companion object {
        private const val TAG = "WardrivingFGS"
        private const val CHANNEL_ID = "wardriving_survey"
        private const val NOTIF_ID = 1

        /** How long a ping waits for its mesh ACK before the report is queued anyway. */
        private const val ACK_WAIT_MS = 15_000L
        const val ACTION_START = "org.wardriving.android.START"
        const val ACTION_MANUAL_PING = "org.wardriving.android.MANUAL_PING"
        const val ACTION_RELOAD = "org.wardriving.android.RELOAD"
        const val EXTRA_MAC = "org.wardriving.android.MAC"

        /** Set while the service is alive, so the Activity can drive actions on it. */
        @Volatile
        private var instanceRef: SurveyForegroundService? = null

        /**
         * Explicitly (re)provision the Wardriving channel on the connected radio and
         * report the result. Connect auto-provisions, but a user needs a deliberate
         * "provision this radio" action with a visible outcome.
         */
        fun provisionNow() {
            val svc = instanceRef ?: run {
                LiveState.log("provision: not connected")
                return
            }
            svc.scope.launch {
                val b = svc.bridge ?: run {
                    LiveState.log("provision: connect a radio first")
                    return@launch
                }
                try {
                    val idx = b.ensureWardrivingChannel()
                    LiveState.channelSlot = idx.raw
                    LiveState.log("provisioned: Wardriving at slot ${idx.raw}")
                } catch (e: Exception) {
                    LiveState.log("provision failed: ${e.message}")
                }
                LiveState.notifyChanged()
            }
        }

        fun start(context: Context, mac: String? = null) {
            val i = Intent(context, SurveyForegroundService::class.java).setAction(ACTION_START)
            if (mac != null) i.putExtra(EXTRA_MAC, mac)
            startCompat(context, i)
        }

        /** Manual "Ping now" — UNCONDITIONAL (explicit intent beats the smart gate). */
        fun manualPing(context: Context) {
            startCompat(context, Intent(context, SurveyForegroundService::class.java)
                .setAction(ACTION_MANUAL_PING))
        }

        /** Re-read mode/interval/smart toggles after the user changes them. */
        fun reloadSurveyConfig(context: Context) {
            startCompat(context, Intent(context, SurveyForegroundService::class.java)
                .setAction(ACTION_RELOAD))
        }

        private fun startCompat(context: Context, i: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastUnavailableLog = 0L
    /** GPS listeners are registered ONCE — startRuntime() and onStartCommand both
     *  want to start the feed, and double-registering would double-notify. */
    @Volatile
    private var gpsStarted = false

    /** P23 web `GPS_LOCK_FIXES` latch: consecutive in-range fixes seen so far
     *  (lock flips at GPS_LOCK_FIXES and never flips back). */
    private var lockFixes = 0

    private lateinit var settings: Settings
    private lateinit var api: ServerApi
    private lateinit var reports: PendingReports

    /** Injected by RadioConnector after connect; the app-wide radio bridge. */
    @Volatile
    var bridge: org.wardriving.core.bridge.MeshtasticBridge? = null
        set(value) {
            field = value
            startRuntime()
        }

    /** Latest fix (set by the in-service location listener). */
    @Volatile
    var lastKnownPosition: Pair<Double, Double>? = null

    var survey: SurveyEngine = SurveyEngine.fromSettings("active", null)

    // ── smart runtime state (web client globals) ────────────────────────────
    private var backoff = SmartBackoff()
    private var gate: UtilizationGateState? = null
    private var lastPingAt = 0L
    private var sessionStart = true
    private var lastChUtil: Int? = null
    private var gridIndex: GridIndex? = null
    private var gridHasData = false
    // Delta-sync state (t_4665d77a): durable per-server cursor + ETag.
    // A delta poll upserts into [gridCellsByKey]; only the periodic FULL
    // backstop replaces the map wholesale (decay + aged-out cells).
    private val gridCellsByKey = java.util.LinkedHashMap<Pair<Int, Int>, GridCell>()
    private fun gridSyncState(): GridSyncState =
        GridSyncState.restore(settings.gridSyncStateFor(settings.serverBase))
    private fun persistGridSync(s: GridSyncState) =
        settings.setGridSyncState(settings.serverBase, s.serialize())
    private val dots = SessionDots()

    /** Dot archive spool (D1/D6): every painted dot's CURRENT state, durable
     *  until the server ACKs it. Rows keyed by the iOS SessionDot.dotId scheme
     *  (pktId survives rung transitions); fold latches past 400. */
    private val dotSpool = DotSyncSpool(
        load = { readDotSpool() },
        save = { writeDotSpool(it) },
        latched = { getSharedPreferences("wardriving", Context.MODE_PRIVATE)
            .getBoolean("dotSyncFoldLatched", false) },
        setLatched = { v -> getSharedPreferences("wardriving", Context.MODE_PRIVATE)
            .edit().putBoolean("dotSyncFoldLatched", v).apply() },
        meta = { readDotSyncMeta() },
        setMeta = { writeDotSyncMeta(it) },
    )
    /** Painted dots already offered to the spool, by wire dot_id (content-state
     *  enqueue: re-offer only when kind/pktId actually changed). */
    private val spooledAt = HashMap<String, String>()
    /** Last spooled position per dot_id — a MOVED dot re-enqueues even with the
     *  same kind (a smart skip dot walks its cell over minutes; spooling only
     *  the kind-pinned first position archived stale coords all drive). */
    private val spooledPos = HashMap<String, Pair<Double, Double>>()
    /** Current archive session label (stamp at survey start). */
    @Volatile private var dotSession: String = ""

    /**
     * v159 co-travel: remembers the most recent foreign node heard with a usable
     * position, so a report can name it (heard_from/heard_lat/heard_lon +
     * client_heard=1) and the server can score co-travel.
     */
    private val coTravel = org.wardriving.core.net.CoTravelTracker()

    private var runtimeStarted = false

    /** LIVE WS feed (t_73627c08) — server-confirmed GREEN dots (web/iOS parity). */
    private var liveFeed: LiveFeed? = null
    private var liveRefreshAt = 0L
    /** pollLoop and WS-heard refreshes must never interleave the dot-promotion section. */
    private val gridMutex = Mutex()
    /** Guards the guid-pending flush loop (suspend-safe, unlike synchronized). */
    private val guidFlushMutex = Mutex()

    /**
     * Network (re)connect → force a ladder refetch regardless of TTL
     * (LADDER_REFRESH_POLICY.md §2). A pending force set while a fetch is in
     * flight survives and is consumed by the next fetch that actually starts.
     */
    private val ladderNetworkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            LadderRefresh.requestForce()
            scope.launch { LadderRefresh.refresh(api, force = true) }
        }
    }

    override fun onCreate() {
        instanceRef = this
        super.onCreate()
        createChannel()
        settings = Settings(this)
        api = ServerApi(settings)
        // Ladder reconnect trigger: register once; unregistered in onDestroy.
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(ladderNetworkCallback)
        }
        reports = PendingReports(
            load = { readQueue() },
            save = { writeQueue(it) },
        )
        survey = SurveyEngine.fromSettings(settings.surveyMode, settings.intervalMs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIF_ID, notification, types)
        else startForeground(NOTIF_ID, notification)

        // GPS runs REGARDLESS of the radio: the map's blue dot and follow-me must
        // track the phone from app open, even before (or without) a radio connect
        // (user report 2026-10-25: "gps blue does not seem to move often" — the
        // feed was gated behind the bridge, so no radio = no fix updates).
        startGpsOnce()

        // LIVE feed (web/iOS parity): open at SERVICE start, not on radio
        // connect — iOS opens at controller init. Events gate on
        // bridge.myNodeNum(), so a radioless socket greens nothing.
        startLiveFeed()

        when (intent?.action) {
            ACTION_MANUAL_PING -> {
                scope.launch { sendPing(manual = true) }
                return START_STICKY
            }
            ACTION_RELOAD -> {
                // Server-switch parity with iOS serverChanged(previousServerBase:)
                // (Gregory 2026-12-01): session dots belong to the server they
                // were earned on. reloadSurveyConfig fires on every successful
                // server connect, so a PROD<->DEV switch with the same radio
                // must never keep painting the old server's dots. The map is
                // blanked by connectToServer's LiveState.updateGrid(emptyList());
                // here the dot store resets too, and sessionStart re-arms so
                // the next tick behaves as a session start (parity with iOS
                // serverChanged resetting lastSessionStartAt). Un-delivered
                // uploads are safe: report/dot queues are per-server
                // partitioned (contract section 8 srv stamping) and roam back
                // to their origin server.
                // Close the OLD server's session row BEFORE the switch (iOS
                // serverChanged -> closeSessionNow("radio-change") parity;
                // parity-delta scan 2026-12-05 HIGH). Synchronous-ish on a
                // daemon thread with a short grace: the creds are still the old
                // server's at this point, so the close lands on the right row.
                // The next startRuntime() re-opens on the new server (60-s
                // cooldown inside startSession guards a fast PROD<->PROD flap).
                Thread {
                    runCatching { runBlocking { withTimeout(3_000L) { api.endSession("server-switch") } } }
                }.apply { isDaemon = true; start() }.join(3_500L)
                dots.clear()
                sessionStart = true
                applySettings()
                return START_STICKY
            }
            else -> {
                // A system restart loses the intent extras; reuse the radio the user
                // picked last (persisted) instead of scanning for any radio.
                val mac = intent?.getStringExtra(EXTRA_MAC)
                    ?: SurveyTarget.mac
                    ?: settings.lastRadioMac.takeIf { it.isNotBlank() }
                RadioConnector.connectAndStart(this, scope, this, mac) { msg ->
            android.util.Log.i(TAG, "conn: $msg")
            LiveState.log(msg)
        }
            }
        }
        return START_STICKY
    }

    /** Re-read user settings into the live runtime. */
    private fun applySettings() {
        survey = SurveyEngine.fromSettings(settings.surveyMode, settings.intervalMs)
        if (settings.surveyMode == SurveyMode.ACTIVE.name.lowercase()) survey = survey.arm(System.currentTimeMillis())
        LiveState.notifyChanged()
    }

    // ── runtime loops ───────────────────────────────────────────────────────

    private fun startRuntime() {
        if (runtimeStarted) return
        runtimeStarted = true
        survey = SurveyEngine.fromSettings(settings.surveyMode, settings.intervalMs)
        survey = survey.arm(System.currentTimeMillis())
        sessionStart = true
        // Archive session label (iOS D3 parity): stamp every new spool row with
        // this survey start's id so the server can group a drive's dots.
        dotSession = "and%s".format(System.currentTimeMillis())
        // Server-side session lifecycle (iOS parity: startSessionIfNeeded at
        // controller init; parity-delta scan 2026-12-05 HIGH). Opens/resumes the
        // ward_sessions row for this client; the server's 30-min TTL is the
        // backstop. 60-s cooldown inside startSession() guards toggle spam.
        scope.launch { api.startSession("android ${BuildConfig.VERSION_NAME}") }
        backoff = SmartBackoff()
        startGpsOnce()   // already running if the FGS started before the bridge
        scope.launch { watchPackets() }
        scope.launch { pollLoop() }
        scope.launch { nodesLoop() }
        scope.launch { flushLoop() }
        // The smart/survey ticker: web client's setInterval(smartTick, 1000).
        scope.launch {
            while (isActive) {
                try { smartTick(System.currentTimeMillis()) } catch (e: Exception) {
                    android.util.Log.w(TAG, "smartTick: ${e.message}")
                }
                // P24 (web 1 s ticker parity): the pending-dot REAPER runs on
                // EVERY tick REGARDLESS of survey mode — Passive included, and
                // even with no radio (smartTick returns early there) — so a
                // stuck gray pending dot always drops to red and files its
                // poll-timeout report instead of hanging until some other
                // event happens to publish.
                publishDots()
                delay(1_000L)
            }
        }
    }

    /** Port of app.js smartTick() — the whole decision pipeline, every second. */
    private suspend fun smartTick(now: Long) {
        val bridge = this.bridge ?: return
        val pos = lastKnownPosition

        gate = ChannelUtilizationGate.next(gate, lastChUtil, settings.smartConfig(), now)

        // 3x3 context around us from the last grid poll
        val ctx = SmartCells.fromGrid(
            pos?.first, pos?.second, GridMath.DEFAULT_CELL_SIZE, gridIndex, gridHasData,
        )

        val cfg = settings.smartConfig()
        // Progressive backoff: movement (leaving the anchored 3x3) + progress (rank rise)
        // Smart-OFF freeze (Gregory 2026-12-12, RadioBridge.tick parity): while
        // Smarting is disabled the ladder does not move — fixed-cadence pings
        // must not inflate it toward the 60-min cap ("the time at a max of 20s").
        if (pos != null) {
            val c = GridMath.latLonToCell(pos.first, pos.second, GridMath.DEFAULT_CELL_SIZE)
            backoff = backoff.trackIfEnabled(c.x, c.y, ctx.current?.rank ?: 0, cfg.enabled)
        }

        val cur = ctx.current
        val nonGreen = !gridHasData || cur == null || !cur.green
        val bcMs = backoff.nextWaitMs(cfg, cfg.enabled)
        val decision = SmartPing.decide(
            PingDecisionInput(
                smartEnabled = cfg.enabled,
                nowMs = now,
                lastPingAtMs = lastPingAt,
                gateBlocks = ChannelUtilizationGate.blocks(gate, cfg, now),
                current = ctx.current,
                gridHasData = gridHasData,
                backoffMs = bcMs,
                sessionStart = sessionStart,
                cfg = cfg,
            )
        )
        LiveState.lastDecision = "smart:${decision.reason}"

        // MODE GATE (parity with app.js): the auto-survey ticker only exists in
        // ACTIVE mode — Passive means "no automatic TX". Without this, smart-off
        // decision would return ping=true every interval and flood the mesh.
        val autoAllowed = settings.surveyMode == "active"
        if (decision.ping && autoAllowed) {
            if (decision.reason == PingDecision.REASON_SESSION_START) sessionStart = false
            if (nonGreen) backoff = backoff.stepOnPollIfEnabled(cur?.rank ?: 0, cfg, cfg.enabled)
            lastPingAt = now
            sendPing(manual = false)
        } else if (!autoAllowed) {
            // Passive: surface why nothing was sent; never transmit.
            LiveState.lastDecision = "passive"
        } else if (cfg.enabled) {
            // Skip dots — classification fix (Gregory 2026-11-29): the paint
            // layer consumes PingDecision.classify, NEVER re-derives from the
            // reason string. PENDING (floor/refresh-wait/...) => no dot: TX is
            // imminent, a "declined" breadcrumb there is the two-clock drift.
            // oldest-collapse rule (2026-11-25) still governs covered/utilization.
            val skip = PingDecision.classify(decision.reason, cfg.enabled)
            val kind = when (skip) {
                DotSkip.COVERED -> DotKind.COVERED
                DotSkip.UTILIZATION -> DotKind.CONGESTED
                else -> null
            }
            if (kind != null && pos != null) {
                dots.addSkip(pos.first, pos.second, kind, now,
                             GridMath.latLonToCell(pos.first, pos.second).toString())
                publishDots()
            }
        }
    }

    /** One survey ping: fail-closed on an unverified channel (never leaks).
     *  GUID v2 (2026-11-28, board t_db1a19b3): coords are registered on the
     *  INTERNET path FIRST; only `2|<guid>` goes on air, and ONLY for a guid
     *  the server acked (or a spooled guid that acked on a later flush). */
    private suspend fun sendPing(manual: Boolean) {
        val bridge = this.bridge ?: return
        val pos = lastKnownPosition
        if (pos == null) {
            LiveState.lastDecision = "no fix"
            return
        }
        if (!LiveState.gpsLocked && !manual) {
            LiveState.lastDecision = "no GPS lock"
            return
        }
        // ── v2 path: register THIS guid first, then flush any spooled ones.
        // Registration-first beats flush-first under flight-mode→reconnect:
        // the CURRENT guid (the one about to go on air this instant) gets the
        // first network attempt; backlog heals from the next ping onward. ──
        val guid = org.wardriving.core.net.SurveyGuid.mint()
        val acked = api.registerSurveyGuid(guid, pos.first, pos.second)
        if (acked?.contains("guid:$guid") != true) guidPending[guid] = pos
        guidFlushMutex.withLock {
            val it = guidPending.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                val a = api.registerSurveyGuid(e.key, e.value.first, e.value.second)
                if (a?.contains("guid:" + e.key) == true) it.remove()
            }
        }
        try {
            val handle = bridge.sendSurveyPingGuid(guid)
            // The mesh packet id IS the server's "dot ackId": it identifies this ping
            // end to end, so the report can be correlated with the RF hearing and the
            // exact dot can be greened when the ACK lands.
            val pktId = handle.id.raw
            lastSurveyPktId = NodeIds.unsigned(pktId)   // web _lastSurveyPacketId (P18 flag pkt_id)
            dots.add(pos.first, pos.second, DotKind.PENDING, System.currentTimeMillis(), pktId)
            publishDots()
            LiveState.lastDecision = if (manual) "ping (manual)" else "ping"
            LiveState.log(if (manual) "ping (manual)" else "ping 2|$guid")
            if (manual) sessionStart = false
            // Do NOT block the survey loop on the ACK: watch it in its own coroutine.
            reportAfterAck(handle, pos, pktId)
        } catch (e: org.wardriving.core.bridge.MeshtasticBridge.ChannelUnavailableException) {
            val now = System.currentTimeMillis()
            if (now - lastUnavailableLog > 10_000L) {
                android.util.Log.w(TAG, "survey held: ${e.message}")
                lastUnavailableLog = now
            }
            LiveState.lastDecision = "held: channel"
            LiveState.log("HOLD: ${e.message}")
            // Web/Android parity: surface a VISIBLE error when TX cannot be attempted
            LiveState.txError = "No verified Wardriving channel — cannot transmit"
            scope.launch {
                delay(10_000L)
                LiveState.txError = null
                LiveState.notifyChanged()
            }
        } catch (e: Exception) {
            LiveState.lastDecision = "ping failed: ${e.message}"
            // Surface visible error for other TX failures
            LiveState.txError = "Ping failed: ${e.message}"
            scope.launch {
                delay(10_000L)
                LiveState.txError = null
                LiveState.notifyChanged()
            }
        }
    }

    /** guid -> (lat, lon): pending internet registrations (bounded, flushed on
     *  every ping). Insertion-ordered so the bound drops the OLDEST. The wire
     *  never carries coordinates regardless — a pending guid is unresolvable
     *  server-side, so a send with an unflushed guid is privacy-safe. */
    private val guidPending =
        java.util.Collections.synchronizedMap(object : java.util.LinkedHashMap<String, Pair<Double, Double>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Double, Double>>?) = size > 400
        })

    // ── server: grid + ladder ───────────────────────────────────────────────

    private suspend fun pollLoop() {
        // Session start: force a ladder fetch (bootstrap / first success).
        LadderRefresh.refresh(api, force = true)
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            // TTL tick inside the loop (policy checks age vs Ladder.REFRESH_TTL_MS
            // and any pending reconnect force); the 15 s grid cadence is unchanged.
            LadderRefresh.refresh(api)
            refreshGridOnce()
            delay(15_000L)
        }
    }

    /**
     * One grid fetch + every session-dot promotion. Behind a Mutex because the
     * LIVE feed also triggers refreshes on `heard` events (throttled) — two
     * concurrent fetch/update passes would interleave the dot promotions.
     */
    private suspend fun refreshGridOnce() = gridMutex.withLock {
        val sync = gridSyncState()
        val plan = sync.plan(System.currentTimeMillis())
        val pollStarted = System.currentTimeMillis()
        val res = api.fetchGrid(300, settings.consumedHops(),
            sinceMs = if (plan.mode == GridSyncState.Mode.DELTA) plan.sinceMs else 0L,
            ifNoneMatch = plan.ifNoneMatch)
        if (res.error != null) {
            android.util.Log.w(TAG, "grid: ${res.error}")
            return@withLock
        }
        if (res.kind == ServerApi.GridKind.NOT_MODIFIED) {
            sync.onNotModified()
            return@withLock // 304: keep last-known grid, skip rebuild entirely
        }
        val merged: List<GridCell> = when (res.kind) {
            ServerApi.GridKind.DELTA -> {
                for (c in res.cells) gridCellsByKey[Pair(c.cellX, c.cellY)] = c
                gridCellsByKey.values.toList()
            }
            else -> { // FULL backstop: replace wholesale — decay + aged-out cells
                gridCellsByKey.clear()
                for (c in res.cells) gridCellsByKey[Pair(c.cellX, c.cellY)] = c
                res.cells
            }
        }
        if (res.kind == ServerApi.GridKind.DELTA) sync.onDeltaSuccess(pollStarted, res.etag)
        else sync.onFullSuccess(pollStarted)
        persistGridSync(sync)
        // Feed the merged set through the existing downstream path below.
        val cells = merged
        if (true) {
            val ladder = LiveState.ladder
            gridHasData = cells.isNotEmpty()
            val rows = java.util.HashMap<Cell, GridRow>(cells.size)
            for (c in cells) {
                rows[Cell(c.cellX, c.cellY)] = GridRow(
                    green = c.isGreen(ladder),
                    provenTs = c.lastTs,
                    rank = c.rank(ladder),
                )
            }
            gridIndex = GridIndex.of(rows)
            LiveState.updateGrid(cells)
            // CO-TRAVEL promotion (user rule 2026-10-25): when the server
            // reports that one of THIS session's packets was co-travel
            // evidence, promote that exact dot to pink IN PLACE — the pink
            // marker is the session dot, never a synthetic cell-centre dot.
            // The server already excluded the row from the cell's coverage.
            val coPkts = HashSet<Long>()
            for (c in cells) coPkts.addAll(c.coTravelPkts)
            val n1 = dots.promoteToCoTravel(coPkts)
            // Cell-based (web parity, user 2026-10-25): a flagged co-travel
            // cell pinks EVERY session dot inside it, not just pkt-matched.
            val n2 = dots.promoteToCoTravelInCells(cells)
            if (n1 + n2 > 0) publishDots()
            // Observer-tier promotion (user model 2026-10-28): a teal/yellow
            // dot is THIS SESSION's own dot, promoted in place when the
            // server reports its packet (pktId) was confirmed by a paired
            // ping client + recon client (obs_teal_pkts / obs_yellow_pkts).
            val teal = HashSet<Long>(); val yellow = HashSet<Long>()
            val promos = HashMap<Long, org.wardriving.core.net.ObsPromotion>()
            for (c in cells) {
                teal.addAll(c.obsTealPkts)
                yellow.addAll(c.obsYellowPkts)
                promos.putAll(c.obsPromotions)
            }
            val n3 = dots.promoteToObserved(teal, yellow, promos)
            if (n3 > 0) publishDots()
            if (cells.isNotEmpty()) LiveState.log("grid ${cells.size} cells (${LiveState.ladder.name})")
        }
    }

    /** Node badges refresh (web client refreshNodes) — 60 s. */
    private suspend fun nodesLoop() {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val nodes = api.fetchNodes()
            if (nodes.isNotEmpty()) LiveState.updateNodes(nodes)
            delay(60_000L)
        }
    }

    private suspend fun flushLoop() {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            // Dot archive rides the same 60 s cadence (flushDots no-ops when the
            // spool is empty or offline; failures keep every row — ack-only trim).
            flushDots()
            LiveState.queueCount = reports.size()
            if (reports.size() > 0) {
                // Per-server partition (contract §8): only entries stamped for
                // the CURRENT server ship. Foreign-server entries answer RETRY
                // so the queue keeps them untouched — switching back (roaming)
                // drains them again. Legacy entries without "srv" ship once.
                val current = settings.serverBase.trimEnd('/')
                val outcome = reports.flush { item ->
                    val srv = (item["srv"] as? String)?.trimEnd('/')
                    if (!srv.isNullOrEmpty() && srv != current) {
                        PendingReports.SendResult.RETRY
                    } else {
                        // P21 (web flushQueue app.js:3680 `ts: item.ts || Date.now()`):
                        // ts is backstamped at FLUSH time, not at collection —
                        // a queue entry that sat offline 40 min must not claim
                        // collection-time freshness the server cannot verify.
                        val (result, status) = api.postReport(item - "srv" + mapOf("ts" to System.currentTimeMillis()))
                        // 401 = the server wants an API key we don't have. Never fail
                        // silently: the queue is retryable (so a key added later flushes
                        // it), but the UI must say why nothing lands.
                        if (status == 401) {
                            LiveState.authError = true
                            selfHealCreds401()  // t_0a7cfcd6: bad per-server pair -> re-mint
                        } else if (status in 200..299) LiveState.authError = false
                        result
                    }
                }
                LiveState.queueCount = reports.size()
                if (outcome.sent > 0) LiveState.notifyChanged()
            }
            delay(PendingReports.FLUSH_INTERVAL_MS)
        }
    }

    @Volatile private var lastSelfHealMs = 0L

    /**
     * t_0a7cfcd6 self-heal: a stored per-server pair can be wrong (e.g. written
     * by the pre-1.6.1 Settings-Save race that mixed a stale secret into the
     * current server's entry). A 401 is the signal: drop that server's entry,
     * re-mint one via open registration, and let the retryable queue flush on
     * the next cycle. Cooldown keeps a legitimately admin-keyed server from
     * being hammered.
     */
    private suspend fun selfHealCreds401() {
        val s = Settings(this)
        val base = s.serverBase
        if (base.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastSelfHealMs < 60_000) return
        lastSelfHealMs = now
        s.removeCreds(base)
        val issued = ServerApi(s).registerClient("wardriving-android")
        if (issued != null) {
            s.putCreds(base, issued.first, issued.second, s.regionCode)
            LiveState.authError = false
            android.util.Log.i("WardrivingSvc", "self-heal: re-registered client ${issued.first} for $base after 401")
        } else {
            android.util.Log.w("WardrivingSvc", "self-heal: re-register failed for $base")
        }
    }

    /**
     * Await this ping's ACK for up to [ACK_WAIT_MS], then act on it.
     *
     * P17 (web reportAckedFact parity): an UN-ACKED ping files NO position
     * report at all — the reaper's `note:"poll-timeout"` record (in
     * [publishDots]) is the single DROP fact, so one lost ping never produces
     * both a RED timeout AND a client_acked=false report. Only the ACKED
     * path queues, and `maybeQueueReport` then sends `client_acked = true`.
     */
    private fun reportAfterAck(
        handle: org.meshtastic.sdk.MessageHandle,
        pos: Pair<Double, Double>,
        pktId: Int,
    ) {
        scope.launch {
            val state = try {
                withTimeoutOrNull(ACK_WAIT_MS) {
                    handle.state.first {
                        it is org.meshtastic.sdk.SendState.Acked || it is org.meshtastic.sdk.SendState.Failed
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "ack wait failed for pkt=$pktId: ${e.message}")
                null
            }
            val acked = state is org.meshtastic.sdk.SendState.Acked
            // P17: ONLY acked pings file a position report. A direct ack has
            // no measurable MeshPacket, so rssi/snr/hops are omitted there
            // (never fabricated — web's -70/6/1 were invented RF facts).
            if (acked) {
                dots.ackOrFallback(pktId)
                // filed at the DOT's own cell (web 2026-11-01 lesson)
                maybeQueueReport(pos, pktId, acked)
                // the ack RECEIPT is its own dot at where we are now, tagged
                // with the id so a later server_ack can green it too.
                addAckDot(requestId = pktId)
                // web files a second acked fact at the CURRENT position (step 3
                // of reportAckedFact) — same-cell dedupe: one POST per cell.
                val cur = LiveState.livePosition
                if (cur != null && LiveState.gpsLocked &&
                    GridMath.latLonToCell(cur.first, cur.second) != GridMath.latLonToCell(pos.first, pos.second)) {
                    maybeQueueReport(cur, pktId, true)
                }
            }
        }
    }

    /** Optional internet report (Settings → off by default, like the web client). */
    private fun maybeQueueReport(
        pos: Pair<Double, Double>,
        pktId: Int,
        acked: Boolean,
        rssi: Double? = null,
        snr: Double? = null,
        hops: Int? = null,
    ) {
        if (!settings.reportOverInternet()) return
        val now = System.currentTimeMillis()
        // No fabricated rssi/snr/hops: only values MEASURED from a triggering
        // packet ride along (nulls are omitted below). Invented values
        // (-70/6/1) were being stored as if they were real RF evidence. The
        // packet id, our node number and the real ACK state are facts, so
        // those go in their place.
        val body = mutableMapOf<String, Any?>(
            "lat" to pos.first, "lon" to pos.second,
            // P22 (web reportAppId): per-device identity, never the shared
            // constant — the server/leaderboard tell wardrivers apart.
            "src" to "app", "app_id" to settings.deviceId(),
            "role" to "wardriver",
            // Per-server queue partition (contract §8): the server this was
            // collected FOR, stamped at enqueue time — the drain loop only
            // ever sends an entry to its own server (roaming safety).
            "srv" to settings.serverBase,
            // Packet ids are uint32 too: 4059905496 must not go out as -235061800.
            "pkt_id" to NodeIds.unsigned(pktId),
            "client_acked" to acked,
            // P21: NO ts here — the web client stamps ts at FLUSH time
            // (flushQueue: `ts: item.ts || Date.now()`, app.js:3680), not at
            // collection; the flush loop backstamps.
        )
        rssi?.let { body["rssi"] = it }
        snr?.let { body["snr"] = it }
        hops?.let { body["hops"] = it }
        bridge?.myNodeNum()?.let {
            body["actor_node"] = it
            // Mirror for UI consumers (leaderboard me= prefers the node number).
            LiveState.selfNodeNum = it
        }
        // v159 co-travel: ride the report with the companion we heard. The server
        // stores it as src='telemetry' (never a coverage cell) for co-travel
        // history. nearest-on-own-position so a distant fixed base never shadows
        // the co-located partner (the pink-promotion fix 2026-10-25).
        coTravel.latest(now, ownPos = pos)?.let { c ->
            body["client_heard"] = 1
            body["heard_from"] = c.nodeNum   // already unsigned (Long)
            body["heard_lat"] = c.lat
            body["heard_lon"] = c.lon
        }
        reports.enqueue(body, now)
        LiveState.queueCount = reports.size()
    }

    private fun readQueue(): List<Map<String, Any?>> {
        val raw = getSharedPreferences("wardriving", Context.MODE_PRIVATE).getString("reportQueue", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val m = HashMap<String, Any?>()
                for (k in o.keys()) m[k] = o.opt(k)
                m
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun writeQueue(q: List<Map<String, Any?>>) {
        val arr = JSONArray()
        for (m in q) arr.put(org.json.JSONObject(m as Map<*, *>))
        getSharedPreferences("wardriving", Context.MODE_PRIVATE).edit()
            .putString("reportQueue", arr.toString()).apply()
    }

    // ── radio packets: heard-dots + channel utilization ─────────────────────

    /** Recon forward throttle (web client parity: max one obs per 5 s). */
    private var lastObsForwardAt = 0L

    /** Implicit-ack throttle, keyed by the ping's embedded lat/lon (~per-cell). */
    private val lastImplicitAckAt = HashMap<String, Long>()

    /** client_heard flag throttle (web `heardPostAt`, app.js:2494): one flag
     *  per 300 m cell per 10 s (web `clientFlagMin`). */
    private val heardFlagAt = HashMap<String, Long>()

    /** u32 id of the last survey ping we sent — the client_heard flag carries
     *  it as pkt_id so the server can echo it into co_travel_pkts and pink the
     *  exact dot (web `_lastSurveyPacketId`, app.js:2529). */
    private var lastSurveyPktId: Long? = null

    private suspend fun watchPackets() {
        val b = this.bridge ?: return
        b.packets().collect { pkt ->
            try {
                // a "0|lat|lon" survey text from ANOTHER node = a third party heard us.
                // Our OWN packet echoes back from the radio too, so skip it by node
                // number — otherwise every ping instantly "proves" itself.
                val text = pkt.asText()
                // Web onHeard parity: EVERY foreign decoded packet earns a purple
                // rx dot at our spot (2.5 s burst coalesce, GPS floor). Web's
                // radio client fires onHeard for any non-self decoded packet.
                if (b.myNodeNum() == null || NodeIds.unsigned(pkt.from) != b.myNodeNum()) {
                    addRxDot()
                    // P18 (web postClientFlag("heard",…) app.js:2517): every
                    // foreign decoded packet earns its own client_heard flag,
                    // 10 s per-cell throttled — INDEPENDENT of co-travel.
                    clientHeardFlag(b, pkt)
                }
                if (text != null && text.startsWith("0|") &&
                    NodeIds.unsigned(pkt.from) != b.myNodeNum()
                ) {
                    dots.promoteLatestPending(DotKind.HEARD)
                    publishDots()
                    // RECON FORWARD (web client parity, user model 2026-10-28):
                    // forward this foreign wardriving position report to the
                    // server as an observation (src="obs"), extending coverage
                    // past the server's own RF ear. Gated by the recon toggle
                    // + the internet-report key path (no server auth = nothing
                    // to post with); never forwards our own node.
                    if (settings.reconEnabled() && settings.reportOverInternet()) {
                        forwardReconObservation(b, text, pkt)
                    }
                } else if (text != null && text.startsWith("0|") &&
                    b.myNodeNum() != null && NodeIds.unsigned(pkt.from) == b.myNodeNum()
                ) {
                    // IMPLICIT ACK (web reportAckedFact parity): our OWN survey
                    // echoed back by a router = the mesh DELIVERED our packet,
                    // even if the direct want_ack didn't resolve. A rebroadcast
                    // KEEPS the original packet id, so match THE dot that sent
                    // it (exact first, newest-pending fallback only if the id
                    // is unusable), plus the ack-received dot at where we are.
                    // Throttled ~per-cell; the server classify is monotone so a
                    // late ack only confirms.
                    val parts = text.split("|")
                    val ilat = parts.getOrNull(1)?.toDoubleOrNull()
                    val ilon = parts.getOrNull(2)?.toDoubleOrNull()
                    val now = System.currentTimeMillis()
                    val ckey = "${ilat},${ilon}"
                    if (ilat != null && ilon != null && now - (lastImplicitAckAt[ckey] ?: 0L) >= 10_000L) {
                        lastImplicitAckAt[ckey] = now
                        dots.ackOrFallback(pkt.id)
                        addAckDot(requestId = pkt.id)
                        // REAL measurements from the echo packet we just heard
                        // (rx_rssi is optional; rx_snr reads 0.0 when unset;
                        // hops = hopStart-hopLimit like the recon forward) —
                        // omitted when the packet carries nothing, never
                        // fabricated (the web's -70/6/1 constants were).
                        maybeQueueReport(
                            ilat to ilon, pkt.id, acked = true,
                            rssi = pkt.rx_rssi?.let { it.toDouble() },
                            snr = pkt.rx_snr.takeIf { it != 0f }?.toDouble(),
                            hops = if (pkt.hop_start != 0 || pkt.hop_limit != 0)
                                pkt.hop_start - pkt.hop_limit else null,
                        )
                    }
                }
                // device metrics → channel utilization (feeds the hysteresis gate)
                val dec = pkt.decoded
                if (dec != null && dec.portnum == org.meshtastic.proto.PortNum.TELEMETRY_APP) {
                    val tel = org.meshtastic.proto.Telemetry.ADAPTER.decode(dec.payload)
                    tel.device_metrics?.channel_utilization?.let { u -> lastChUtil = u.toInt() }
                }
                // v159 co-travel: a foreign node's position packet names our
                // companion. The sender is a uint32 on the wire but a signed Int in
                // Kotlin — normalise it, or node 4133635932 arrives as -161331364 and
                // looks like a different radio. Self-echo is filtered by node number
                // when the SDK knows ours, with a proximity guard as the fallback.
                val payload = dec?.payload
                if (dec != null && payload != null &&
                    dec.portnum == org.meshtastic.proto.PortNum.POSITION_APP
                ) {
                    val p = org.meshtastic.proto.Position.ADAPTER.decode(payload)
                    coTravel.noteHeard(
                        sender = NodeIds.unsigned(pkt.from),
                        latI = p.latitude_i,
                        lonI = p.longitude_i,
                        ts = System.currentTimeMillis(),
                        selfNodeNum = b.myNodeNum(),
                        ownPos = lastKnownPosition,
                    )
                    // RECON FORWARD (t_30032c9e): a foreign standard POSITION_APP
                    // heard over RF -> POST src="obs" so the server records it
                    // with src='recon' (SNR/RSSI where the radio reported them,
                    // precision_bits from the wire, pkt_id = the wire packet id).
                    // RF-only: MQTT-heard packets (via_mqtt / transport 5) are
                    // never forwarded; never our own node.
                    if (settings.reconEnabled() && settings.reportOverInternet() &&
                        !pkt.via_mqtt && pkt.transport_mechanism.value != 5 &&
                        b.myNodeNum() != null &&
                        NodeIds.unsigned(pkt.from) != b.myNodeNum()
                    ) {
                        forwardReconPosition(b, p, pkt)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * POST a foreign standard POSITION_APP heard over RF as a recon
     * observation (t_30032c9e, web app.js parity): lat/lon from the wire
     * 1e7-scaled coords, precision_bits / altitude when the packet carries
     * them, rssi/snr only when the radio reported them (rx_snr 0f = none),
     * pkt_id = the wire packet id. Shares the 5 s recon-forward throttle.
     * Fail-open, like forwardReconObservation.
     */
    private fun forwardReconPosition(
        b: org.wardriving.core.bridge.MeshtasticBridge,
        p: org.meshtastic.proto.Position,
        pkt: org.meshtastic.proto.MeshPacket,
    ) {
        val latI = p.latitude_i ?: return
        val lonI = p.longitude_i ?: return
        if (latI == 0 && lonI == 0) return
        val pos = lastKnownPosition ?: return
        val now = System.currentTimeMillis()
        if (now - lastObsForwardAt < 5_000L) return
        lastObsForwardAt = now
        val myNum = b.myNodeNum() ?: return
        val actor = NodeIds.unsigned(pkt.from)
        val relay = runCatching { NodeIds.unsigned(pkt.relay_node) }.getOrNull()
        val hops = if (pkt.hop_start != 0 || pkt.hop_limit != 0)
            pkt.hop_start - pkt.hop_limit else null
        val body = mutableMapOf<String, Any?>(
            "src" to "obs",
            "observer_role" to "recon",
            "app_id" to settings.deviceId(),
            "srv" to settings.serverBase,
            "actor_node" to actor,
            "listener_node" to myNum,
            "lat" to latI / 1e7,
            "lon" to lonI / 1e7,
            "obs_lat" to pos.first,
            "obs_lon" to pos.second,
            "hops" to hops,
            "relay_node" to relay?.takeIf { NodeIds.isValid(it) },
            "portnum" to "POSITION_APP",
            "pkt_id" to runCatching { NodeIds.unsigned(pkt.id) }.getOrNull(),
            "precision_bits" to p.precision_bits.takeIf { it != 0 },
            "alt" to p.altitude.takeIf { it != 0 },
            "rssi" to pkt.rx_rssi?.toDouble(),
            "snr" to pkt.rx_snr.takeIf { it != 0f }?.toDouble(),
        )
        reports.enqueue(body, now)
        LiveState.queueCount = reports.size()
        LiveState.log("recon-forward POSITION_APP actor=${NodeIds.format(actor)} " +
            "hops=${hops ?: "-"}")
    }

    /**
     * POST a foreign wardriving ping as a recon observation (web app.js parity):
     * src="obs", observer_role="recon", the heard actor + parsed lat/lon, our
     * own position (obs_lat/obs_lon), the packet id, hop count, and the RELAY
     * node — MeshPacket.relay_node, the node that relayed the ping into OUR
     * radio, as we saw it ("the channel message should show what node relayed
     * the message as seen by the recon node", 2026-10-28). Throttled like the
     * web client (5 s). Fail-open: a queue/enqueue error must never disturb the
     * packet watch.
     */
    private fun forwardReconObservation(
        b: org.wardriving.core.bridge.MeshtasticBridge,
        text: String,
        pkt: org.meshtastic.proto.MeshPacket,
    ) {
        val parts = text.split("|")
        val lat = parts.getOrNull(1)?.toDoubleOrNull() ?: return
        val lon = parts.getOrNull(2)?.toDoubleOrNull() ?: return
        val pos = lastKnownPosition ?: return
        val now = System.currentTimeMillis()
        if (now - lastObsForwardAt < 5_000L) return
        lastObsForwardAt = now
        val myNum = b.myNodeNum() ?: return
        val actor = NodeIds.unsigned(pkt.from)
        val relay = runCatching { NodeIds.unsigned(pkt.relay_node) }.getOrNull()
        // hop count like the web client: hopStart - hopLimit when both present
        // (0 = direct, no relay; null = unknown). Keep 0 — a direct hear is
        // the strongest evidence, and the consumed-hops filter depends on it.
        val hops = if (pkt.hop_start != 0 || pkt.hop_limit != 0) pkt.hop_start - pkt.hop_limit else null
        val body = mutableMapOf<String, Any?>(
            "src" to "obs",
            "observer_role" to "recon",
            // P22 per-device app_id (web reportAppId).
            "app_id" to settings.deviceId(),
            // Per-server queue partition (contract §8) — see maybeQueueReport.
            "srv" to settings.serverBase,
            "actor_node" to actor,
            "listener_node" to myNum,
            "lat" to lat,
            "lon" to lon,
            "obs_lat" to pos.first,
            "obs_lon" to pos.second,
            "hops" to hops,
            "relay_node" to relay?.takeIf { NodeIds.isValid(it) },
            "portnum" to "TEXT_MESSAGE_APP",
            "pkt_id" to runCatching { NodeIds.unsigned(pkt.id) }.getOrNull(),
            // P21: no ts at collection — the flush loop backstamps (web).
        )
        reports.enqueue(body, now)
        LiveState.queueCount = reports.size()
        LiveState.log(
            "recon-forward actor=${NodeIds.format(actor)} @ $lat,$lon" +
            " hops=${hops ?: "-"}" +
            (relay?.takeIf { NodeIds.isValid(it) }?.let { " via=${NodeIds.format(it)}" } ?: "")
        )
    }

    /**
     * P18 — standalone client_heard flag per FOREIGN decoded packet (web
     * postClientFlag("heard", …), app.js:2496-2533): a purple-dot hear is its
     * own server fact, filed at OUR live position, throttled 10 s per 300 m
     * cell (web `clientFlagMin` + per-cell `heardPostAt`), and INDEPENDENT of
     * co-travel promotion — the co-travel tracker only ever RODE the acked
     * report; here the hear itself earns the POST.
     *
     * Body keys follow the web flag exactly: lat/lon (our position), src=app,
     * per-device app_id, actor_node, client_heard=1 (client_acked=0), pkt_id
     * (our last survey ping — the dot this hear should promote server-side),
     * heard_from (the foreign node) and heard_lat/heard_lon (where THAT node
     * was, when its packet carried a position). rssi/snr/hops are REAL
     * measurements from the triggering packet, omitted when it carries none —
     * the web's -70/6/1 constants are never copied over.
     */
    private fun clientHeardFlag(
        b: org.wardriving.core.bridge.MeshtasticBridge,
        pkt: org.meshtastic.proto.MeshPacket,
    ) {
        if (!settings.reportOverInternet()) return
        if (!LiveState.gpsLocked) return        // GPS floor (web postClientFlag)
        val pos = lastKnownPosition ?: return  // web: the flag rides _clientLat/_clientLon
        val now = System.currentTimeMillis()
        val cellKey = GridMath.latLonToCell(pos.first, pos.second).toString()
        if (now - (heardFlagAt[cellKey] ?: 0L) < 10_000L) return
        heardFlagAt[cellKey] = now
        if (heardFlagAt.size > 200) {           // bound memory on long drives (web)
            heardFlagAt.entries.removeAll { (_, t) -> now - t > 10_000L }
        }
        // Where the companion was, IF its packet carried a position (web
        // _at.position — null otherwise, and we never invent one).
        var heardLat: Double? = null
        var heardLon: Double? = null
        runCatching {
            val dec = pkt.decoded
            if (dec != null && dec.portnum == org.meshtastic.proto.PortNum.POSITION_APP) {
                val p = org.meshtastic.proto.Position.ADAPTER.decode(dec.payload!!)
                // latitude_i/longitude_i are nullable in this SDK (RadioBridge:360
                // lesson) — null means no position; never invent one.
                val latI = p.latitude_i
                val lonI = p.longitude_i
                if (latI != null && lonI != null) {
                    heardLat = latI / 1e7
                    heardLon = lonI / 1e7
                }
            }
        }
        val body = mutableMapOf<String, Any?>(
            "lat" to pos.first, "lon" to pos.second,
            "src" to "app", "app_id" to settings.deviceId(),
            "client_acked" to 0, "client_heard" to 1,
            "pkt_id" to lastSurveyPktId,
            "heard_from" to NodeIds.unsigned(pkt.from),
            "heard_lat" to heardLat, "heard_lon" to heardLon,
            // Per-server queue partition (contract §8) — see maybeQueueReport.
            "srv" to settings.serverBase,
            // P21: no ts at collection — the flush loop backstamps (web).
        )
        b.myNodeNum()?.let { body["actor_node"] = it }
        pkt.rx_rssi?.let { body["rssi"] = it.toDouble() }
        pkt.rx_snr.takeIf { it != 0f }?.let { body["snr"] = it.toDouble() }
        if (pkt.hop_start != 0 || pkt.hop_limit != 0) body["hops"] = pkt.hop_start - pkt.hop_limit
        reports.enqueue(body, now)
        LiveState.queueCount = reports.size()
    }

    // ── LIVE feed (web `handleLiveEvent` parity over /ws; iOS LiveFeed port) ──

    /** Live WS port discovered via GET {base}/api/health `ws_port` for
     *  DIRECT-http servers (P20, web app.js:523-535); null = same-origin. */
    @Volatile
    private var discoveredWsPort: Int? = null

    /**
     * Open the live feed once: needs "report over internet" + a server. The
     * socket stays up for the service's life; backoff/reconnect is the
     * feed's job (1→30 s, clean open resets).
     */
    private fun startLiveFeed() {
        if (liveFeed != null) return
        if (!settings.reportOverInternet() || settings.serverBase.isEmpty()) return
        val feed = LiveFeed(
            urlProvider = { LiveFeedGate.liveURLWithWsPort(settings.serverBase, discoveredWsPort) },
            onEvent = { json -> scope.launch { handleLiveJson(json) } },
            onLog = { msg -> android.util.Log.i(TAG, msg); LiveState.log(msg) },
        )
        liveFeed = feed
        scope.launch {
            // P20 (web app.js:523-535): a DIRECT-http server does NOT serve
            // /ws on its REST port — the real WS port is /api/health's
            // ws_port. Discover it before the first open so we never hold a
            // socket on the wrong port (the funnel masks this today);
            // https / tailnet bases keep same-origin /ws and skip the probe.
            if (settings.serverBase.startsWith("http://")) {
                api.fetchHealth()?.let { h ->
                    LiveFeedGate.wsPortFromHealth(h)?.let { port ->
                        discoveredWsPort = port
                        android.util.Log.i(TAG, "live: ws port $port (direct http, /api/health)")
                    }
                }
            }
            feed.start()
        }
    }

    /**
     * One WS frame -> gate -> dots. iOS handleLive parity: batch frames unwrap
     * recursively; grid refresh fires on every ladder event; only the core
     * LiveGates trigger set may green, and only OUR packets (self-echo from
     * our own /api/report arrives here too and must NEVER green).
     */
    private fun handleLiveJson(json: String) {
        val ev = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        val out = LiveFeedGate.handleEvent(ev, bridge?.myNodeNum(), dots) { glyph, replyId ->
            // P15 (web app.js:2007-2016): the server chose the glyph, we are
            // the transmitter ONLY — and only while the radio is connected
            // (web `radioClient && radioClient.isConnected`).
            val b = bridge ?: return@handleEvent
            if (!b.isConnected) return@handleEvent
            val ch = b.wardrivingChannelIndex?.raw
            scope.launch {
                runCatching { b.sendReaction(glyph, replyId, ch) }
                    .onSuccess { txId ->
                        LiveState.log(
                            "tapback-relayed: $glyph reply=0x${replyId.toString(16)} " +
                                "tx=0x${txId.toString(16)} ch=${ch ?: "-"}",
                        )
                    }
                    .onFailure { e -> LiveState.log("tapback-relay-err: ${e.message}") }
            }
        }
        if (out.refresh) refreshLiveThrottled()
        if (out.confirmed > 0) {
            publishDots()
            LiveState.log("server-confirmed → dot(s) green")
        }
    }

    /** Web refreshes the grid on every heard event; 2 s floor (iOS
     *  liveRefreshAt parity) so a burst or one big batch frame can't storm
     *  the server. */
    private fun refreshLiveThrottled() {
        val now = System.currentTimeMillis()
        if (now - liveRefreshAt < 2_000L) return
        liveRefreshAt = now
        scope.launch { refreshGridOnce() }
    }

    private fun publishDots() {
        // web reapPendingDots parity: pending dots older than one poll cycle +
        // 8 s grace go DROP(red) AND each one files a poll-timeout report at
        // its OWN position (GPS floor, like web postTimeoutReport).
        val expired = dots.expirePending(System.currentTimeMillis(), settings.intervalMs + 8_000L)
        if (expired.isNotEmpty() && LiveState.gpsLocked && settings.reportOverInternet()) {
            for (d in expired) reportPollTimeout(d)
        }
        val snap = dots.snapshot()
        LiveState.updateDots(snap)
        syncDots(snap)
    }

    /**
     * Dot-sync funnel (iOS SurveyController.syncDots parity): enqueue the
     * CURRENT state of every painted dot. The wire dot_id is stable across rung
     * transitions when a pkt id exists ("p<pktId>"), else round4 cell + kind
     * hex; the server's INSERT-OR-IGNORE makes re-sends free, so we only skip
     * rows whose content signature is unchanged since the last offer.
     */
    private fun syncDots(snap: List<SessionDot>) {
        if (settings.serverBase.isEmpty()) return
        val batch = ArrayList<Map<String, Any?>>()
        for (d in snap) {
            val latQ = Math.round(d.lat * 1e4) / 1e4
            val lonQ = Math.round(d.lon * 1e4) / 1e4
            val dotId = d.pktId?.let { "p$it" }
                ?: "c${Math.round(d.lat * 1e4)}_x${Math.round(d.lon * 1e4)}_${d.kind.color.removePrefix("#")}"
            // Content = kind + pkt id + POSITION; ts stays excluded (VOLATILE —
            // moveTo(...now) churns it every second and a ts-based signature
            // re-spooled + re-waked the flush loop forever). Position is IN:
            // moveTo changes lat/lon WITHOUT changing kind, and that dot is the
            // drive's actual track. The 11 m dead-band stops GPS jitter (tens
            // of feet) from re-spooling every tick.
            val prev = spooledPos[dotId]
            val movedM = prev?.let {
                kotlin.math.hypot(d.lat - it.first, d.lon - it.second) * 111_000.0
            } ?: Double.MAX_VALUE
            val sig = "${d.kind}${d.pktId}"
            if (spooledAt[dotId] == sig && movedM < 12.0) continue
            spooledAt[dotId] = sig
            spooledPos[dotId] = d.lat to d.lon
            batch.add(
                mapOf(
                    "srv" to settings.serverBase.trimEnd('/'),
                    "dot_id" to dotId,
                    "session_id" to dotSession,
                    "ts" to d.ts,
                    "lat" to d.lat,
                    "lon" to d.lon,
                    "kind" to d.kind.color,
                    "count" to 1L,
                    "first_ts" to d.ts,
                    "last_ts" to d.ts,
                    "tier" to 0L,
                    // THE JOIN KEY (dot-only model, Gregory 2026-12-07): the mesh
                    // packet id this dot's survey ping carried (the dot's ackId).
                    // The server grades the dot via an exact pkt_id match against
                    // a retained hearing (server RF ear OR a recon client on the
                    // Wardriving channel) — without it the dot can never climb to
                    // green server-side. null for dots that never had a packet.
                    "pkt_id" to d.pktId?.let { NodeIds.unsigned(it).toLong() },
                ),
            )
        }
        // ONE spool load/save for the whole pass (iOS enqueue([rows]) parity) —
        // per-dot saves rewrote the entire durable JSON per changed dot.
        dotSpool.enqueueRows(batch, settings.serverBase)
        LiveState.pendingDotCount = dotSpool.pending(settings.serverBase)
        LiveState.dotsStallMin = dotSpool.stallInfo(LiveState.pendingDotCount)?.second ?: 0
    }


    /** Send one batch; the server's acked list is the ONLY trim frontier. */
    private suspend fun flushDots() {
        val srv = settings.serverBase
        if (srv.isEmpty() || !settings.reportOverInternet()) return
        flushFrontier(srv)
    }

    /** frontier send (also used by the sync best-effort on service stop). */
    private suspend fun flushFrontier(srv: String) {
        val (session, rows) = dotSpool.batch(srv)
        if (rows.isEmpty()) {
            // probe, never a cycle — but a drained queue ends a stale band.
            dotSpool.resetIfDrained()
            return
        }
        val acked = api.postDots(session, rows)
        if (acked == null) {
            // Honest failure signal (iOS console parity): rows stay spooled.
            android.util.Log.w("WardrivingFGS", "dots: send failed (rows=${rows.size})")
            dotSpool.noteAttempt(rows.size, 0)
            LiveState.dotsStallMin = dotSpool.stallInfo(dotSpool.pending(srv))?.second ?: 0
            return
        }
        dotSpool.markAcked(acked.toSet(), srv)
        dotSpool.noteAttempt(rows.size, acked.size)
        android.util.Log.i("WardrivingFGS", "dots sync: sent=${rows.size} acked=${acked.size} pending=${dotSpool.pending(srv)}")
        LiveState.pendingDotCount = dotSpool.pending(srv)
        LiveState.dotsStallMin = dotSpool.stallInfo(LiveState.pendingDotCount)?.second ?: 0
        LiveState.notifyChanged()
    }

    /**
     * iOS flushDotsSyncQuickly parity: best-effort final send at service stop —
     * runs BEFORE scope.cancel() in onDestroy so the rows can still ship; a
     * lost race only delays the archive (spool keeps every row until acked).
     */
    private fun flushDotsSyncQuickly() {
        val srv = settings.serverBase
        if (srv.isEmpty() || !settings.reportOverInternet()) return
        val (session, rows) = dotSpool.batch(srv)
        if (rows.isEmpty()) return
        Thread {
            try {
                runBlocking {
                    withTimeout(5_000L) {
                        val acked = api.postDots(session, rows)
                        if (acked != null) dotSpool.markAcked(acked.toSet(), srv)
                        else dotSpool.noteAttempt(rows.size, 0)
                    }
                }
            } catch (_: Exception) { /* spool keeps the rows; the next start drains */ }
        }.apply { isDaemon = true; start() }.join(7_000L)
    }

    private fun readDotSpool(): List<Map<String, Any?>> {
        val raw = getSharedPreferences("wardriving", Context.MODE_PRIVATE).getString("dotSpool", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val m = HashMap<String, Any?>()
                for (k in o.keys()) m[k] = o.opt(k)
                m
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun writeDotSpool(q: List<Map<String, Any?>>) {
        val arr = JSONArray()
        for (m in q) arr.put(org.json.JSONObject(m as Map<*, *>))
        getSharedPreferences("wardriving", Context.MODE_PRIVATE).edit()
            .putString("dotSpool", arr.toString()).apply()
    }

    /** Exception band meta ({syncOk, stall}, epoch s) — durable across kills
     *  so a 3-day offline boot is still an exception with honest minutes. */
    private fun readDotSyncMeta(): Map<String, Any?> {
        val raw = getSharedPreferences("wardriving", Context.MODE_PRIVATE)
            .getString("dotSyncMeta", "{}") ?: "{}"
        return try {
            val o = org.json.JSONObject(raw)
            val m = HashMap<String, Any?>()
            for (k in o.keys()) m[k] = o.opt(k)
            m
        } catch (e: Exception) { emptyMap() }
    }

    private fun writeDotSyncMeta(m: Map<String, Any?>) {
        getSharedPreferences("wardriving", Context.MODE_PRIVATE).edit()
            .putString("dotSyncMeta", org.json.JSONObject(m as Map<*, *>).toString()).apply()
    }

    /**
     * Web postTimeoutReport parity: body is the timeout FACT — src app, our
     * node, `note:"poll-timeout"`, rssi null — filed at the DOT's position.
     * Never a fabricated ack state; the server turns that into the red cell.
     */
    private fun reportPollTimeout(d: org.wardriving.core.net.SessionDot) {
        val now = System.currentTimeMillis()
        val body = mutableMapOf<String, Any?>(
            "lat" to d.lat, "lon" to d.lon,
            // P22 per-device app_id (web reportAppId).
            "src" to "app", "app_id" to settings.deviceId(),
            "srv" to settings.serverBase,
            "note" to "poll-timeout",
            "rssi" to null,
            // P21: no ts at collection — the flush loop backstamps (web).
        )
        bridge?.myNodeNum()?.let { body["actor_node"] = it }
        reports.enqueue(body, now)
        LiveState.queueCount = reports.size()
    }

    /**
     * Web addAckDot parity: an ack receipt is its OWN dot at where we are when
     * the ack lands, tagged with the request id so a later server_ack greens
     * it. Same burst (< 2.5 s) MOVES the previous dot + bumps the stamp; the
     * green survives the move (web never overwrites CONFIRMED). GPS floor.
     */
    private var lastAckDotId = 0L
    private var lastAckDotAt = 0L
    private fun addAckDot(requestId: Int?) {
        if (!LiveState.gpsLocked) return
        val cur = LiveState.livePosition ?: return
        val now = System.currentTimeMillis()
        if (lastAckDotId != 0L && now - lastAckDotAt < 2_500L &&
            dots.moveTo(lastAckDotId, cur.first, cur.second, now, DotKind.ACKED) != null) {
            if (requestId != null) dots.stampPkt(lastAckDotId, requestId)
            lastAckDotAt = now
            publishDots()
            return
        }
        val d = dots.add(cur.first, cur.second, DotKind.ACKED, now, requestId)
        lastAckDotId = d.id
        lastAckDotAt = now
        publishDots()
    }

    /**
     * Web addRxDot parity: one purple dot per local RX burst (2.5 s coalesce —
     * inside a burst the dot MOVES with us, it does not stack). GPS floor.
     */
    private var lastRxDotId = 0L
    private var lastRxDotAt = 0L
    private fun addRxDot() {
        if (!LiveState.gpsLocked) return
        val cur = LiveState.livePosition ?: return
        val now = System.currentTimeMillis()
        if (lastRxDotId != 0L && now - lastRxDotAt < 2_500L &&
            dots.moveTo(lastRxDotId, cur.first, cur.second, now) != null) {
            lastRxDotAt = now
            return   // moved in place; snapshot repaint rides the next publish
        }
        val d = dots.add(cur.first, cur.second, DotKind.HEARD, now)
        lastRxDotId = d.id
        lastRxDotAt = now
        publishDots()
    }

    // ── GPS ─────────────────────────────────────────────────────────────────

    /** Idempotent GPS start — safe to call from onStartCommand AND startRuntime. */
    private fun startGpsOnce() {
        if (gpsStarted) return
        gpsStarted = true
        startGpsFeed()
    }

    private fun startGpsFeed() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        // Seed from the last KNOWN fix: indoor devices can take minutes to deliver a
        // live callback, and the web client's watchPosition hands back a cached fix
        // immediately. Without this the app sits at 'GPS —' and never pings.
        try {
            val seeded = listOf(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "fused" else null,
                "gps", "network",
            ).filterNotNull().firstNotNullOfOrNull { p ->
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()
            }
            if (seeded != null && lastKnownPosition == null) {
                lastKnownPosition = seeded.latitude to seeded.longitude
                LiveState.livePosition = lastKnownPosition
                LiveState.gpsAccuracyM = if (seeded.hasAccuracy()) seeded.accuracy else null
                LiveState.gpsNote = "cached fix"
                android.util.Log.i(TAG, "seeded from last known: ${seeded.latitude},${seeded.longitude}")
            } else if (seeded == null) {
                LiveState.gpsNote = "waiting"
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "last-known seed failed: ${e.message}")
        }

        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: android.location.Location) {
                if (location.latitude == 0.0 && location.longitude == 0.0) return
                // GPS floor (web client GPS_MAX_ACCURACY_M = 80): a coarse fix must
                // never be reported as a survey position.
                val acc = if (location.hasAccuracy()) location.accuracy else 9999f
                LiveState.gpsAccuracyM = acc
                // P23 (web GPS_LOCK_FIXES, app.js:1206-1240): the lock LATCHES.
                // Three CONSECUTIVE in-range (≤80 m) fixes are needed before
                // lock=true — a cold-start first fix is often cell-coarse — and
                // once locked it NEVER unlocks: one coarse fix driving through a
                // tree line must not disable a proven lock (web lesson). A
                // coarse fix only resets the streak (the fixes must be
                // consecutive), never the latch.
                if (acc <= GPS_MAX_ACCURACY_M) {
                    if (lockFixes < GPS_LOCK_FIXES) lockFixes++
                    if (lockFixes >= GPS_LOCK_FIXES) LiveState.gpsLocked = true
                } else {
                    lockFixes = 0
                }
                lastKnownPosition = location.latitude to location.longitude
                LiveState.livePosition = location.latitude to location.longitude
                LiveState.notifyChanged()
            }
            @Deprecated("deprecated") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        // Register FUSED first (API 31+): it fuses GPS + WiFi/cell and is what the
        // web client's watchPosition actually uses. Indoors GPS alone delivers nothing
        // (observed: locations = 0 after 5 min), so fused is what makes the loop work
        // away from a clear sky view.
        val registered = mutableListOf<String>()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                lm.requestLocationUpdates(
                    android.location.LocationManager.FUSED_PROVIDER, 2000L, 1f, listener,
                )
                registered += "fused"
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "fused location register failed: ${e.message}")
        }
        // GPS next — best accuracy when outdoors
        try {
            if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 2000L, 1f, listener)
                registered += "gps"
            }
        } catch (e: SecurityException) {
            LiveState.gpsNote = "permission denied"
            android.util.Log.e(TAG, "location permission denied for GPS provider", e)
        }
        try {
            if (lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(android.location.LocationManager.NETWORK_PROVIDER, 5000L, 5f, listener)
            }
        } catch (_: SecurityException) {}
    }

    // ── notification / lifecycle ────────────────────────────────────────────

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Survey", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Wardriving survey active")
            .setContentText("Radio + GPS running — mapping in the background")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instanceRef = null
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.unregisterNetworkCallback(ladderNetworkCallback)
        }
        liveFeed?.stop()
        liveFeed = null
        // Close the server-side session row BEFORE scope.cancel() kills the
        // coroutine that would run it (iOS closeSessionNow("app-terminate")
        // parity; parity-delta scan 2026-12-05 HIGH). Daemon thread + short
        // grace, same pattern as flushDotsSyncQuickly above: a lost close is
        // benign — the server's 30-min TTL expires the row.
        Thread {
            runCatching { runBlocking { withTimeout(3_000L) { api.endSession("service-destroy") } } }
        }.apply { isDaemon = true; start() }.join(3_500L)
        flushDotsSyncQuickly()   // before scope.cancel(): the send still needs it
        scope.cancel()
        super.onDestroy()
    }
}

/** Web client GPS_MAX_ACCURACY_M — fixes coarser than this are not survey-grade. */
private const val GPS_MAX_ACCURACY_M = 80f

/** Web client GPS_LOCK_FIXES (app.js:1211) — consecutive in-range fixes that
 *  arm the (latching) GPS lock. */
private const val GPS_LOCK_FIXES = 3