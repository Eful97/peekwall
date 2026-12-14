package com.smartmirror.sender.protocol

import org.json.JSONObject

/** One entry of `welcome.rooms[]` for a sender (§6.2). */
data class RoomSummary(
    val roomId: String,
    val name: String,
    val platform: String,
    val busy: Boolean,
    val pairing: List<String>,
) {
    val supportsPin: Boolean get() = pairing.isEmpty() || pairing.contains("pin")
    val supportsQr: Boolean get() = pairing.isEmpty() || pairing.contains("qr")

    companion object {
        fun fromJson(json: JSONObject?): RoomSummary? {
            if (json == null) return null
            val roomId = json.optString("roomId")
            if (roomId.isEmpty()) return null
            val pairing = buildList {
                val array = json.optJSONArray("pairing") ?: return@buildList
                for (index in 0 until array.length()) {
                    val value = array.optString(index)
                    if (value.isNotEmpty()) add(value)
                }
            }
            return RoomSummary(
                roomId = roomId,
                name = json.optString("name").ifEmpty { roomId }.take(64),
                platform = json.optString("platform").take(16),
                busy = json.optBoolean("busy", false),
                pairing = pairing,
            )
        }
    }
}

/** `welcome` (§6.2): receiver form carries pin/code/qr, sender form carries rooms. */
data class Welcome(
    val peerId: String,
    val roomId: String?,
    val pin: String?,
    val code: String?,
    val qr: String?,
    val rooms: List<RoomSummary>,
    val expiresIn: Int?,
    val serverName: String?,
    val serverVersion: String?,
)

/** `pair-result` (§6.4), success or failure. */
data class PairResult(
    val ok: Boolean,
    val reason: String?,
    val sessionId: String?,
    val roomId: String?,
    val peer: PeerRef?,
    val attemptsRemaining: Int?,
    val retryAfterMs: Long?,
    val offerDeadlineMs: Long?,
)

/** `error` (§6.11). `details` is kept opaque; helpers expose the two known keys. */
data class ServerError(
    val code: String,
    val message: String?,
    val retryable: Boolean,
    val details: JSONObject?,
) {
    val attemptsRemaining: Int?
        get() = details?.optInt("attemptsRemaining", -1)?.takeIf { it >= 0 }
    val retryAfterMs: Long?
        get() = details?.optLong("retryAfterMs", -1L)?.takeIf { it >= 0L }
}

data class PeerLeft(val sessionId: String?, val reason: String)

data class PeerJoined(val sessionId: String?, val peer: PeerRef?)

/**
 * Defensive parsers for every server→client message this sender cares about.
 *
 * Contract rules honoured here: unknown fields are ignored, missing optional fields are
 * tolerated, and a malformed payload never throws — it yields `null`/defaults so the
 * socket survives a bad frame (§3, §10.7).
 */
object ServerMessages {
    fun welcome(payload: JSONObject): Welcome {
        val rooms = buildList {
            val array = payload.optJSONArray("rooms") ?: return@buildList
            for (index in 0 until array.length()) {
                RoomSummary.fromJson(array.optJSONObject(index))?.let(::add)
            }
        }
        val server = payload.optJSONObject("server")
        return Welcome(
            peerId = payload.optString("peerId"),
            // optString turns JSON null into the text "null".
            roomId = if (payload.isNull("roomId")) null else payload.optString("roomId").ifEmpty { null },
            pin = payload.optString("pin").ifEmpty { null },
            code = payload.optString("code").ifEmpty { null },
            qr = payload.optString("qr").ifEmpty { null },
            rooms = rooms,
            expiresIn = if (payload.has("expiresIn")) payload.optInt("expiresIn") else null,
            serverName = server?.optString("name")?.ifEmpty { null },
            serverVersion = server?.optString("version")?.ifEmpty { null },
        )
    }

    fun pairResult(payload: JSONObject): PairResult = PairResult(
        ok = payload.optBoolean("ok", false),
        reason = payload.optString("reason").ifEmpty { null },
        sessionId = payload.optString("sessionId").ifEmpty { null },
        roomId = payload.optString("roomId").ifEmpty { null },
        peer = PeerRef.fromJson(payload.optJSONObject("peer")),
        attemptsRemaining = if (payload.has("attemptsRemaining")) {
            payload.optInt("attemptsRemaining")
        } else {
            null
        },
        retryAfterMs = if (payload.has("retryAfterMs")) payload.optLong("retryAfterMs") else null,
        offerDeadlineMs = if (payload.has("offerDeadlineMs")) {
            payload.optLong("offerDeadlineMs")
        } else {
            null
        },
    )

    fun error(payload: JSONObject): ServerError = ServerError(
        code = payload.optString("code").ifEmpty { "INTERNAL" },
        message = payload.optString("message").ifEmpty { null },
        retryable = payload.optBoolean("retryable", false),
        details = payload.optJSONObject("details"),
    )

    fun peerLeft(payload: JSONObject): PeerLeft = PeerLeft(
        sessionId = payload.optString("sessionId").ifEmpty { null },
        reason = payload.optString("reason").ifEmpty { "disconnect" },
    )

    fun peerJoined(payload: JSONObject): PeerJoined = PeerJoined(
        sessionId = payload.optString("sessionId").ifEmpty { null },
        peer = PeerRef.fromJson(payload.optJSONObject("peer")),
    )

    /** `answer.payload.sdp.sdp`, or `null` when the shape is wrong. */
    fun answerSdp(payload: JSONObject): String? {
        val sdp = payload.optJSONObject("sdp") ?: return null
        if (sdp.optString("type") != "answer") return null
        return sdp.optString("sdp").ifEmpty { null }
    }

    /** `ice.payload.candidate`: object → candidate, explicit `null` → end marker. */
    fun remoteIce(payload: JSONObject): RemoteIce? {
        if (!payload.has("candidate")) return null
        if (payload.isNull("candidate")) return RemoteIce.EndOfCandidates
        val candidate = IcePayload.fromJson(payload.optJSONObject("candidate")) ?: return null
        return RemoteIce.Candidate(candidate)
    }
}
