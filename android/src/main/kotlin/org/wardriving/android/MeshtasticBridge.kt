// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import okio.ByteString
import org.meshtastic.sdk.Frame
import org.wardriving.core.bridge.MeshtasticBridge
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * Reaction-send primitive on the radio bridge (P15, server-chosen tapbacks).
 *
 * The glyph is ALWAYS server-chosen (`tapback_direction` over WS — web
 * app.js:2007-2016); the client is only the transmitter. The wire encoding
 * below is the byte-for-byte Kotlin port of the web client's radio.js
 * (`sendReaction` radio.js:1474-1484, `encodeReactionPacket` radio.js:693-697,
 * `encodeMeshPacket` radio.js): a ToRadio{packet} envelope holding a
 * MeshPacket{to=BROADCAST, channel?, decoded=Data{portnum=1, payload=glyph
 * UTF-8, reply_id (field 7, fixed32), emoji=1 flag (field 8, fixed32)},
 * id=random u32, want_ack=true}. Sending the exact same bytes as the web
 * client keeps the mesh + server ear seeing identical tapbacks from both
 * clients.
 */

/** Unsigned-varint (u32) — radio.js `pvarint`. */
private fun pvarint(value: Int): ByteArray {
    var n = value.toLong() and 0xFFFFFFFFL
    val out = ByteArrayOutputStream(5)
    while (n >= 0x80) { out.write(((n.toInt() and 0x7F) or 0x80)); n = n shr 7 }
    out.write(n.toInt())
    return out.toByteArray()
}

/** Fixed32 little-endian — radio.js `pfixed32le`. */
private fun pfixed32le(value: Int): ByteArray =
    byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

private fun buf(vararg parts: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    for (p in parts) out.write(p)
    return out.toByteArray()
}

/**
 * Data-message bytes for a reaction — port of radio.js:693-698
 * `encodeReactionData`: tag 0x08/1 = Data.portnum (field 1, varint),
 * 0x12 = Data.payload (field 2, the glyph as UTF-8), 0x3d = Data.reply_id
 * (field 7, fixed32), 0x45 = Data.emoji (field 8, fixed32, 1 = flag).
 */
internal fun encodeReactionData(glyph: String, replyId: Int): ByteArray {
    val payload = glyph.toByteArray(Charsets.UTF_8)
    return buf(
        byteArrayOf(0x08, 0x01),
        byteArrayOf(0x12), pvarint(payload.size), payload,
        byteArrayOf(0x3d), pfixed32le(replyId),
        byteArrayOf(0x45), pfixed32le(1),
    )
}

/**
 * MeshPacket bytes — port of radio.js `encodeMeshPacket`: field 2 to =
 * BROADCAST (fixed32 0xffffffff), field 3 channel (varint, only when a
 * channel is known — radio.js omits it otherwise), field 4 decoded = the
 * Data bytes, field 6 id (fixed32), field 10 want_ack = true. `from` is
 * deliberately NOT set: the radio fills it (same as the web client).
 */
internal fun encodeReactionMeshPacket(data: ByteArray, id: Int, channelIndex: Int?): ByteArray {
    val parts = ArrayList<ByteArray>(8)
    parts.add(byteArrayOf(0x15)); parts.add(pfixed32le(-1))          // to = BROADCAST
    if (channelIndex != null && channelIndex >= 0) {                 // channel (varint)
        parts.add(byteArrayOf(0x18)); parts.add(pvarint(channelIndex))
    }
    parts.add(byteArrayOf(0x22)); parts.add(pvarint(data.size)); parts.add(data)
    parts.add(byteArrayOf(0x35)); parts.add(pfixed32le(id))
    parts.add(byteArrayOf(0x50, 0x01))                               // want_ack = true
    return buf(*parts.toTypedArray())
}

/**
 * Transmit a tapback REACTION on the radio (the bridge's reaction primitive).
 * Guarded exactly like radio.js:1476 `if (!connected) throw …` — never before
 * the handshake. Writes one ToRadio{packet} frame straight to the transport
 * (the same bytes the web client's `sendRaw` pushes over BLE); the SDK adds no
 * bookkeeping we need for a fire-and-forget tapback. Returns the random u32
 * packet id (for the "tapback-relayed … tx=0x…" journal line, web parity).
 *
 * @param channelIndex Wardriving channel slot (web resolves it by NAME per
 *        tapback); null omits the field and lets the radio use its default.
 */
suspend fun MeshtasticBridge.sendReaction(glyph: String, replyId: Long, channelIndex: Int?): Long {
    if (!isConnected) throw IllegalStateException("not connected")
    val id = Random.nextInt()                        // random u32 (radio.js Math.random()*0xffffffff)
    val mp = encodeReactionMeshPacket(encodeReactionData(glyph, replyId.toInt()), id, channelIndex)
    val toRadio = buf(byteArrayOf(0x0a), pvarint(mp.size), mp)   // ToRadio.packet = field 1
    transport.send(Frame(ByteString.of(*toRadio)))
    return id.toLong() and 0xFFFFFFFFL
}
