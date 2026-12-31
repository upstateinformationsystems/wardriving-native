// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Offline report queue — a strict port of the web client's F3 ring
 * (app.js `queueReport` / `flushQueue`, QUEUE_KEY "wardriving-report-queue").
 *
 * Rules (identical to the web client):
 *  - capped at [CAP] entries, drop-OLDEST (web does `q.slice(-500)`);
 *  - a report is added when a POST fails for a NETWORK reason (never for an auth
 *    rejection — that is not retryable);
 *  - flush keeps entries that hit 401/429/5xx or throw; DROPS entries the server
 *    consumed (200) or permanently rejected (400) — dropping a 400 prevents a
 *    poison entry retrying forever;
 *  - flush runs every 60 s and on connectivity regain.
 *
 * Pure: no I/O. The platform supplies load/save (SharedPreferences on Android).
 */
class PendingReports(
    private val load: () -> List<Map<String, Any?>>,
    private val save: (List<Map<String, Any?>>) -> Unit,
) {
    fun all(): List<Map<String, Any?>> = load()

    fun size(): Int = load().size

    /** Append a report, drop-oldest at the cap. Mirrors queueReport(). */
    fun enqueue(payload: Map<String, Any?>, nowMs: Long) {
        val q = load().toMutableList()
        q.add(payload + mapOf("queued_at" to nowMs))
        save(if (q.size > CAP) q.subList(q.size - CAP, q.size).toList() else q)
    }

    /**
     * Results of attempting to send every queued report. Returns the entries to
     * KEEP, and calls [send] once per entry in FIFO order.
     */
    suspend fun flush(send: suspend (Map<String, Any?>) -> SendResult): FlushOutcome {
        val q = load()
        if (q.isEmpty()) return FlushOutcome(kept = emptyList(), sent = 0, dropped = 0)
        val keep = mutableListOf<Map<String, Any?>>()
        var sent = 0
        var dropped = 0
        for (item in q) {
            when (val r = send(item)) {
                SendResult.OK -> sent++
                SendResult.PERMANENT -> dropped++
                // retryable — keep for later, never lose data
                SendResult.RETRY -> keep.add(item)
            }
        }
        save(keep)
        return FlushOutcome(kept = keep, sent = sent, dropped = dropped)
    }

    enum class SendResult { OK, PERMANENT, RETRY }

    data class FlushOutcome(
        val kept: List<Map<String, Any?>>,
        val sent: Int,
        val dropped: Int,
    )

    companion object {
        const val CAP = 500
        const val FLUSH_INTERVAL_MS = 60_000L

        /** Maps an HTTP status to the web client's keep/drop semantics. */
        fun classify(status: Int, networkFailed: Boolean): SendResult = when {
            networkFailed -> SendResult.RETRY
            status == 200 -> SendResult.OK
            status == 400 -> SendResult.PERMANENT
            status == 401 || status == 429 || status >= 500 -> SendResult.RETRY
            status in 200..299 -> SendResult.OK
            else -> SendResult.PERMANENT
        }
    }
}