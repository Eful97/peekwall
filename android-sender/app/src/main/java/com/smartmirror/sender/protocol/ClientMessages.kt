package com.smartmirror.sender.protocol

import org.json.JSONObject

/**
 * Advisory media parameters advertised with `create-offer` (§6.5).
 *
 * The receiver uses these for its "720p30 + audio" hint; SDP remains authoritative.
 */
data class MediaDescription(
    val video: Boolean = true,
    val audio: Boolean = false,
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val maxBitrateKbps: Int = 2500,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("video", video)
        put("audio", audio)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("maxBitrateKbps", maxBitrateKbps)
    }
}

/** `bye.payload.reason` values used by this sender. */
object ByeReasons {
    const val USER_STOPPED = "user-stopped"
    const val CAPTURE_REVOKED = "capture-revoked"
    const val ERROR = "error"
    const val PEER_LEFT = "peer-left"
}

/**
 * Payload builders for every client→server message this sender is allowed to emit
 * (`join`, `pair-pin`, `create-offer`, `answer`, `ice`, `bye`, `leave`, `ping`, `pong`).
 *
 * Pure functions returning [JSONObject]: no Android, no I/O, unit-testable on the JVM.
 */
object ClientMessages {
    const val ROLE_SENDER = "sender"
    const val PLATFORM_ANDROID = "android"

    /** §6.1 */
    fun join(
        device: DeviceInfo,
        capabilities: List<String> = DEFAULT_CAPABILITIES,
    ): JSONObject = JSONObject().apply {
        put("role", ROLE_SENDER)
        put("device", device.toJson())
        put("capabilities", org.json.JSONArray(capabilities))
    }

    /** §6.3, PIN method. */
    fun pairPin(roomId: String, pin: String): JSONObject = JSONObject().apply {
        put("method", "pin")
        put("roomId", roomId)
        put("pin", pin)
    }

    /** §6.3, QR method — `code` comes from the scanned URI. */
    fun pairQr(roomId: String, code: String): JSONObject = JSONObject().apply {
        put("method", "qr")
        put("roomId", roomId)
        put("code", code)
    }

    /** §6.5 — no [media] when the session only shows photos. */
    fun createOffer(sdp: String, media: MediaDescription?): JSONObject = JSONObject().apply {
        put("sdp", JSONObject().apply {
            put("type", "offer")
            put("sdp", sdp)
        })
        media?.let { put("media", it.toJson()) }
    }

    /** §6.6 */
    fun answer(sdp: String): JSONObject = JSONObject().apply {
        put("sdp", JSONObject().apply {
            put("type", "answer")
            put("sdp", sdp)
        })
    }

    /** §6.7 — pass `null` for end-of-candidates. */
    fun ice(candidate: IcePayload?): JSONObject = JSONObject().apply {
        put("candidate", candidate?.toJson() ?: JSONObject.NULL)
    }

    /** §6.10 */
    fun bye(reason: String = ByeReasons.USER_STOPPED): JSONObject = JSONObject().apply {
        put("reason", reason)
    }

    /** §6.10 */
    fun leave(): JSONObject = JSONObject()

    /** §6.10 — `t` is echoed by the peer's `pong`, never used for expiry. */
    fun ping(t: Long = System.currentTimeMillis()): JSONObject = JSONObject().apply {
        put("t", t)
    }

    /** §6.10 — echo `t` verbatim. */
    fun pong(t: Long): JSONObject = JSONObject().apply {
        put("t", t)
    }

    val DEFAULT_CAPABILITIES: List<String> = listOf("h264", "opus", "audio")
}
