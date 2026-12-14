package dev.smartmirror.protocol

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Envelope of docs/SIGNALING_PROTOCOL.md §3 / Appendix A.
 *
 * Parsing is intentionally strict about structure (v/type/id/payload) because
 * those are the fields the server validates; unknown *fields* are ignored for
 * forward compatibility, and unknown *types* parse successfully but
 * [knownType] is false so callers can log-and-ignore (§3, conformance #7).
 */
data class Device(
    val name: String,
    val platform: Platform,
    val appVersion: String,
    val model: String? = null,
) {
    init {
        require(name.isNotEmpty() && name.length <= 64) { "device.name must be 1-64 chars" }
        require(appVersion.isNotEmpty() && appVersion.length <= 32) {
            "device.appVersion must be 1-32 chars"
        }
        require(model == null || (model.isNotEmpty() && model.length <= 64)) {
            "device.model must be 1-64 chars when present"
        }
    }

    fun toJson(): JsonValue.Obj = jsonObject(
        "name" to jsonString(name),
        "platform" to jsonString(platform.wire),
        "appVersion" to jsonString(appVersion),
        "model" to (model?.let(::jsonString) ?: jsonNull()),
    )
}

data class PeerRef(
    val peerId: String,
    val role: Role,
    val device: Device?,
)

data class Envelope(
    val v: String,
    val type: String,
    val id: String,
    val payload: JsonValue.Obj,
    val ts: Long? = null,
    val replyTo: String? = null,
    val from: PeerRef? = null,
) {
    val knownType: Boolean get() = MessageTypes.isKnown(type)

    fun toJson(): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>()
        fields["v"] = jsonString(v)
        fields["type"] = jsonString(type)
        fields["id"] = jsonString(id)
        if (ts != null) fields["ts"] = jsonInt(ts)
        if (replyTo != null) fields["replyTo"] = jsonString(replyTo)
        if (from != null) {
            val peer = linkedMapOf<String, JsonValue>(
                "peerId" to jsonString(from.peerId),
                "role" to jsonString(from.role.wire),
            )
            from.device?.let { peer["device"] = it.toJson() }
            fields["from"] = JsonValue.Obj(peer)
        }
        fields["payload"] = payload
        return JsonValue.Obj(fields)
    }

    fun toJsonString(): String = Json.write(toJson())

    companion object {
        /**
         * Builds a client→server envelope. Clients must never send `from` or
         * `replyTo` (§3); the constructor has no way to set them here.
         */
        fun client(
            type: String,
            payload: JsonValue.Obj = JsonValue.Obj(emptyMap()),
            id: String = MessageIds.next(),
            ts: Long = System.currentTimeMillis(),
        ): Envelope = Envelope(v = Protocol.VERSION, type = type, id = id, payload = payload, ts = ts)

        fun parse(raw: String): EnvelopeParseResult {
            if (raw.toByteArray(Charsets.UTF_8).size > Protocol.MAX_MESSAGE_BYTES) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.TOO_LARGE,
                    "Frame exceeds ${Protocol.MAX_MESSAGE_BYTES} bytes",
                    fatal = true,
                    closeCode = 1008,
                )
            }

            val root = try {
                Json.parse(raw)
            } catch (exception: JsonException) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_MESSAGE,
                    "Frame is not valid JSON: ${exception.message}",
                    fatal = true,
                    closeCode = 1002,
                )
            }

            val obj = root as? JsonValue.Obj
                ?: return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_MESSAGE,
                    "Frame must be a JSON object",
                    fatal = true,
                    closeCode = 1002,
                )

            val version = obj.string("v")
            if (version == null || !version.matches(Regex("^\\d+\\.[0-9]+$"))) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_VERSION,
                    "Missing or malformed protocol version",
                    fatal = true,
                    closeCode = 1008,
                )
            }
            if (!Protocol.isSupportedVersion(version)) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_VERSION,
                    "Unsupported protocol major version in \"$version\"",
                    fatal = true,
                    closeCode = 1008,
                )
            }

            val type = obj.string("type")
            if (type == null || type.length > 64 || !TYPE_PATTERN.matches(type)) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_MESSAGE,
                    "Missing or malformed \"type\"",
                    fatal = false,
                    closeCode = null,
                )
            }

            val id = obj.string("id")
            if (id == null || !ID_PATTERN.matches(id)) {
                return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_MESSAGE,
                    "Missing or malformed \"id\"",
                    fatal = false,
                    closeCode = null,
                )
            }

            val tsValue = obj["ts"]
            val ts = if (tsValue == null) {
                null
            } else {
                val number = tsValue as? JsonValue.Num
                val integral = number?.integralValue()
                if (integral == null || integral < 0) {
                    return EnvelopeParseResult.Failure(
                        ErrorCode.BAD_MESSAGE,
                        "\"ts\" must be a non-negative integer",
                        fatal = false,
                        closeCode = null,
                    )
                }
                integral
            }

            val payload = obj.obj("payload")
                ?: return EnvelopeParseResult.Failure(
                    ErrorCode.BAD_MESSAGE,
                    "Missing or malformed \"payload\"",
                    fatal = false,
                    closeCode = null,
                )

            val replyTo = obj.string("replyTo")?.takeIf { it.length <= Protocol.MAX_ID_LENGTH }
            val from = obj.obj("from")?.let(::parsePeerRef)

            return EnvelopeParseResult.Success(
                Envelope(
                    v = version,
                    type = type,
                    id = id,
                    payload = payload,
                    ts = ts,
                    replyTo = replyTo,
                    from = from,
                ),
            )
        }

        private fun parsePeerRef(obj: JsonValue.Obj): PeerRef? {
            val peerId = obj.string("peerId") ?: return null
            if (!PEER_ID_PATTERN.matches(peerId)) return null
            val role = Role.fromWire(obj.string("role")) ?: return null
            val device = obj.obj("device")?.let { deviceObject ->
                val name = deviceObject.string("name") ?: return@let null
                val platform = Platform.fromWire(deviceObject.string("platform")) ?: return@let null
                val appVersion = deviceObject.string("appVersion") ?: "unknown"
                Device(
                    name = name.take(64),
                    platform = platform,
                    appVersion = appVersion.take(32),
                    model = deviceObject.string("model")?.take(64),
                )
            }
            return PeerRef(peerId, role, device)
        }

        private val TYPE_PATTERN = Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")
        private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val PEER_ID_PATTERN = Regex("^p_[0-9a-f]{8}$")
    }
}

sealed interface EnvelopeParseResult {
    data class Success(val envelope: Envelope) : EnvelopeParseResult

    data class Failure(
        val code: ErrorCode,
        val message: String,
        val fatal: Boolean,
        val closeCode: Int?,
    ) : EnvelopeParseResult
}

/**
 * Client-generated message ids: `m-<base36 time><counter><4 hex>`, matching
 * `[A-Za-z0-9_-]{1,64}` and unique per socket.
 */
object MessageIds {
    private val sequence = AtomicLong(0)
    private val random = SecureRandom()

    fun next(): String {
        val time = System.currentTimeMillis().toString(36)
        val counter = sequence.incrementAndGet().toString(36)
        val suffix = random.nextInt(0x10000).toString(16).padStart(4, '0')
        return "m-$time$counter$suffix"
    }
}
