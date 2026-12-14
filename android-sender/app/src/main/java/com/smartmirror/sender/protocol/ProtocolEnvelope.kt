package com.smartmirror.sender.protocol

import org.json.JSONObject
import java.security.SecureRandom

/**
 * Protocol constants for SmartMirror signaling v0.1.
 *
 * Source of truth: `docs/SIGNALING_PROTOCOL.md` (frozen). Appendix B lists the same
 * values; keep this object byte-for-byte aligned with it.
 */
object Protocol {
    const val VERSION = "0.1"
    const val MAJOR = 0
    const val SUBPROTOCOL = "smartmirror.v0.1"
    const val PORT = 8787
    const val PATH = "/ws"
    const val MAX_MESSAGE_BYTES = 262_144

    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val HEARTBEAT_TIMEOUT_MS = 45_000L
    const val OFFER_DEADLINE_MS = 30_000L
    const val RECONNECT_GRACE_MS = 60_000L

    /** `ws://<host>:<port>/ws`, with IPv6 literals bracketed. */
    fun websocketUrl(host: String, port: Int = PORT): String {
        val normalizedHost = host.trim().removePrefix("[").removeSuffix("]")
        val renderedHost = if (normalizedHost.contains(':')) "[$normalizedHost]" else normalizedHost
        return "ws://$renderedHost:$port$PATH"
    }

    /** v0.1 accepts any `0.x` minor: minors are additive by contract (§11). */
    fun isSupportedVersion(version: String): Boolean {
        val parts = version.trim().split('.')
        if (parts.size != 2) return false
        val major = parts[0].toIntOrNull() ?: return false
        parts[1].toIntOrNull() ?: return false
        return major == MAJOR
    }
}

/**
 * Server→client peer descriptor (`from`, `peer`, `pair-result.peer`).
 *
 * `device` is optional here on purpose: older servers may omit fields, and the UI only
 * needs a display name. Envelope consumers must ignore unknown fields (§3).
 */
data class DeviceInfo(
    val name: String,
    val platform: String,
    val appVersion: String = "",
    val model: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("platform", platform)
        put("appVersion", appVersion)
        if (model != null) put("model", model)
    }

    companion object {
        fun fromJson(json: JSONObject?): DeviceInfo? {
            if (json == null) return null
            val name = json.optString("name").take(64)
            if (name.isEmpty()) return null
            return DeviceInfo(
                name = name,
                platform = json.optString("platform").take(16),
                appVersion = json.optString("appVersion").take(32),
                model = json.optString("model").take(64).ifEmpty { null },
            )
        }
    }
}

data class PeerRef(
    val peerId: String,
    val role: String,
    val device: DeviceInfo? = null,
) {
    companion object {
        fun fromJson(json: JSONObject?): PeerRef? {
            if (json == null) return null
            val peerId = json.optString("peerId")
            val role = json.optString("role")
            if (peerId.isEmpty() || (role != "sender" && role != "receiver")) return null
            return PeerRef(peerId, role, DeviceInfo.fromJson(json.optJSONObject("device")))
        }
    }
}

/** One signaling frame, in either direction (§3). */
data class Envelope(
    val v: String,
    val type: String,
    val id: String,
    val payload: JSONObject,
    val ts: Long? = null,
    val replyTo: String? = null,
    val from: PeerRef? = null,
) {
    fun payloadString(key: String): String? = payload.optString(key).ifEmpty { null }
    fun payloadObject(key: String): JSONObject? = payload.optJSONObject(key)
    fun payloadBoolean(key: String, fallback: Boolean = false): Boolean =
        if (payload.has(key)) payload.optBoolean(key, fallback) else fallback
}

/**
 * Wire codec for the v0.1 envelope.
 *
 * Encoding always emits `v`, `type`, `id`, and `payload`; `ts` is informational and is
 * never used for expiry (§3). Decoding validates shape only — version *policy* lives in
 * [Protocol.isSupportedVersion] so callers can surface `BAD_VERSION` distinctly.
 */
object EnvelopeCodec {
    private val VERSION_PATTERN = Regex("^\\d+\\.[0-9]+$")
    private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val TYPE_PATTERN = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

    fun encode(
        type: String,
        payload: JSONObject = JSONObject(),
        id: String = MessageIds.next(),
        ts: Long? = System.currentTimeMillis(),
    ): String {
        require(TYPE_PATTERN.matches(type)) { "invalid message type: $type" }
        require(ID_PATTERN.matches(id)) { "invalid message id: $id" }
        val envelope = JSONObject().apply {
            put("v", Protocol.VERSION)
            put("type", type)
            put("id", id)
            if (ts != null) put("ts", ts)
            put("payload", payload)
        }
        return envelope.toString()
    }

    fun decode(raw: String): Envelope? {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        val version = json.optString("v")
        val type = json.optString("type")
        val id = json.optString("id")
        if (!VERSION_PATTERN.matches(version)) return null
        if (!TYPE_PATTERN.matches(type) || type.length > 64) return null
        if (!ID_PATTERN.matches(id)) return null
        val payload = json.optJSONObject("payload") ?: return null

        val ts = if (json.has("ts")) {
            val value = json.optLong("ts", -1L)
            if (value < 0L) return null
            value
        } else {
            null
        }

        return Envelope(
            v = version,
            type = type,
            id = id,
            payload = payload,
            ts = ts,
            replyTo = json.optString("replyTo").ifEmpty { null },
            from = PeerRef.fromJson(json.optJSONObject("from")),
        )
    }

    fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)
}

/**
 * Client message ids: unique per socket, `[A-Za-z0-9_-]`, at most 64 chars (§3).
 * Time + per-process sequence + randomness keeps them sortable and collision-free.
 */
object MessageIds {
    private val random = SecureRandom()
    private val sequence = java.util.concurrent.atomic.AtomicLong(0L)

    fun next(prefix: String = "m"): String {
        val stamp = System.currentTimeMillis().toString(36)
        val seq = sequence.incrementAndGet().toString(36)
        val suffix = Integer.toHexString(random.nextInt()).padStart(8, '0')
        return "$prefix-$stamp$seq$suffix".take(64)
    }
}
