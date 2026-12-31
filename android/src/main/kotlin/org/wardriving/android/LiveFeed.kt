// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Live WS feed (web parity / iOS `LiveFeed` port, t_73627c08). Closures keep
 * this class free of service internals — raw JSON text frames hop to the
 * caller's handler (the service parses + gates via [LiveFeedGate], core
 * `LiveGates` decides). Reconnects with 1→30 s exponential backoff; a clean
 * open resets it. `stop()` is final: no reconnect after.
 *
 * okhttp3 is used deliberately: 4.12.0 is already on the runtime classpath
 * (transitive), it is a battle-tested RFC6455 client, and its client pings
 * detect dead tailnet/funnel connections the way the web client's
 * heartbeat-staleness timer does.
 */
class LiveFeed(
    private val urlProvider: () -> String?,
    private val onEvent: (String) -> Unit,
    private val onLog: (String) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .build()
    private val handler = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var backoffS: Long = 1
    @Volatile private var wantOpen = false
    private var retry: Runnable? = null

    fun start() {
        synchronized(this) {
            if (wantOpen) return
            wantOpen = true
        }
        open()
    }

    /** Final: cancels pending retries and never reconnects. */
    fun stop() {
        val s: WebSocket?
        val r: Runnable?
        synchronized(this) {
            wantOpen = false
            s = ws; r = retry
            ws = null; retry = null
        }
        s?.close(NORMAL_CLOSE, null)
        r?.let { handler.removeCallbacks(it) }
    }

    private fun open() {
        val url = urlProvider()
        if (url == null) {
            onLog("live: no server URL — feed stopped")
            return
        }
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener)
        var go = false
        synchronized(this) {
            if (wantOpen) { ws = socket; go = true }
        }
        if (!go) socket.close(NORMAL_CLOSE, null)
    }

    /** Idempotent: first teardown wins; schedules the single retry. */
    private fun teardown(reason: String?) {
        val s: WebSocket?
        var doRetry = false
        synchronized(this) {
            s = ws
            if (s != null) {
                ws = null
                doRetry = wantOpen
            }
        }
        s?.close(NORMAL_CLOSE, null)
        if (!doRetry) return
        onLog("live: lost ($reason) — retry in ${backoffS}s")
        val delay = backoffS * 1000L
        backoffS = minOf(backoffS * 2, 30L)
        val r = Runnable { if (wantOpen) open() }
        synchronized(this) { retry = r }
        handler.postDelayed(r, delay)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            var mine = false
            synchronized(this@LiveFeed) { if (ws === webSocket) { backoffS = 1; mine = true } }
            if (mine) onLog("wardriving live: connected")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            var mine = false
            synchronized(this@LiveFeed) { mine = ws === webSocket }
            if (mine) onEvent(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            teardown("closed $code")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            teardown(t.message ?: "failure")
        }
    }

    companion object {
        private const val NORMAL_CLOSE = 1000
    }
}
