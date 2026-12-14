package dev.smartmirror.protocol

/**
 * Typed payload parsers/builders for the messages a receiver actually exchanges.
 * Every shape comes from docs/SIGNALING_PROTOCOL.md §6; no field is invented.
 */
object Payloads {

    // -----------------------------------------------------------------------
    // Inbound (server → receiver)
    // -----------------------------------------------------------------------

    fun welcome(envelope: Envelope): Welcome {
        require(envelope.type == "welcome") { "expected welcome, got ${envelope.type}" }
        val payload = envelope.payload
        val peerId = payload.string("peerId") ?: throw ProtocolException("welcome.peerId missing")
        val rooms = payload.array("rooms")?.items.orEmpty().mapNotNull { item ->
            (item as? JsonValue.Obj)?.let(::roomSummary)
        }
        return Welcome(
            peerId = peerId,
            roomId = payload.string("roomId"),
            pin = payload.string("pin"),
            code = payload.string("code"),
            qr = payload.string("qr"),
            expiresIn = payload.integral("expiresIn"),
            rooms = rooms,
        )
    }

    private fun roomSummary(obj: JsonValue.Obj): RoomSummary? {
        val roomId = obj.string("roomId") ?: return null
        return RoomSummary(
            roomId = roomId,
            name = obj.string("name"),
            platform = Platform.fromWire(obj.string("platform")),
            busy = obj.boolean("busy") ?: false,
            pairing = obj.array("pairing")?.items.orEmpty()
                .mapNotNull { (it as? JsonValue.Str)?.value },
        )
    }

    fun pairResult(envelope: Envelope): PairResult {
        require(envelope.type == "pair-result") { "expected pair-result, got ${envelope.type}" }
        val payload = envelope.payload
        val ok = payload.boolean("ok") ?: throw ProtocolException("pair-result.ok missing")
        return PairResult(
            ok = ok,
            sessionId = payload.string("sessionId"),
            roomId = payload.string("roomId"),
            peer = payload.obj("peer")?.let(::peerRef),
            reason = payload.string("reason"),
            attemptsRemaining = payload.integral("attemptsRemaining")?.toInt(),
            retryAfterMs = payload.integral("retryAfterMs"),
        )
    }

    fun qrPayload(envelope: Envelope): QrPayload {
        require(envelope.type == "qr-payload") { "expected qr-payload, got ${envelope.type}" }
        val payload = envelope.payload
        val uri = payload.string("uri") ?: throw ProtocolException("qr-payload.uri missing")
        return QrPayload(
            uri = uri,
            roomId = payload.string("roomId"),
            code = payload.string("code"),
            pin = payload.string("pin"),
            expiresAt = payload.integral("expiresAt"),
        )
    }

    fun peerJoined(envelope: Envelope): PeerJoined {
        require(envelope.type == "peer-joined") { "expected peer-joined, got ${envelope.type}" }
        val payload = envelope.payload
        return PeerJoined(
            sessionId = payload.string("sessionId"),
            peer = payload.obj("peer")?.let(::peerRef),
        )
    }

    fun peerLeft(envelope: Envelope): PeerLeft {
        require(envelope.type == "peer-left") { "expected peer-left, got ${envelope.type}" }
        val payload = envelope.payload
        return PeerLeft(
            sessionId = payload.string("sessionId"),
            reason = PeerLeftReason.fromWire(payload.string("reason")),
            rawReason = payload.string("reason"),
        )
    }

    fun serverError(envelope: Envelope): ServerError {
        require(envelope.type == "error") { "expected error, got ${envelope.type}" }
        val payload = envelope.payload
        val code = payload.string("code") ?: throw ProtocolException("error.code missing")
        return ServerError(
            code = ErrorCode.fromWire(code),
            rawCode = code,
            message = payload.string("message"),
            retryable = payload.boolean("retryable") ?: false,
            details = payload.obj("details"),
        )
    }

    fun offer(envelope: Envelope): Offer {
        require(envelope.type == "create-offer") { "expected create-offer, got ${envelope.type}" }
        val payload = envelope.payload
        val sdp = payload.obj("sdp") ?: throw ProtocolException("create-offer.sdp missing")
        if (sdp.string("type") != "offer") throw ProtocolException("create-offer.sdp.type must be offer")
        val body = sdp.string("sdp") ?: throw ProtocolException("create-offer.sdp.sdp missing")
        val media = payload.obj("media")
        return Offer(
            sdp = body,
            peer = envelope.from,
            video = media?.boolean("video"),
            audio = media?.boolean("audio"),
            width = media?.integral("width")?.toInt(),
            height = media?.integral("height")?.toInt(),
            fps = media?.integral("fps")?.toInt(),
            maxBitrateKbps = media?.integral("maxBitrateKbps")?.toInt(),
        )
    }

    /** `candidate: null` means end-of-candidates and yields [IcePayload.EndOfCandidates]. */
    fun ice(envelope: Envelope): IcePayload {
        require(envelope.type == "ice") { "expected ice, got ${envelope.type}" }
        if (!envelope.payload.has("candidate")) {
            throw ProtocolException("ice.candidate missing (use null for end-of-candidates)")
        }
        val candidate = envelope.payload["candidate"]
        if (candidate is JsonValue.Null) return IcePayload.EndOfCandidates
        val obj = candidate as? JsonValue.Obj ?: throw ProtocolException("ice.candidate must be an object")
        val value = obj.string("candidate") ?: throw ProtocolException("ice.candidate.candidate missing")
        val lineIndex = obj.integral("sdpMLineIndex")?.toInt()
        return IcePayload.Candidate(
            candidate = value,
            sdpMid = obj.string("sdpMid"),
            sdpMLineIndex = lineIndex,
            usernameFragment = obj.string("usernameFragment"),
        )
    }

    fun answeredFrom(envelope: Envelope): PeerRef? = envelope.from

    private fun peerRef(obj: JsonValue.Obj): PeerRef? {
        val peerId = obj.string("peerId") ?: return null
        val role = Role.fromWire(obj.string("role")) ?: return null
        val device = obj.obj("device")?.let { deviceObject ->
            val name = deviceObject.string("name") ?: return@let null
            val platform = Platform.fromWire(deviceObject.string("platform")) ?: return@let null
            Device(
                name = name.take(64),
                platform = platform,
                appVersion = (deviceObject.string("appVersion") ?: "unknown").take(32),
                model = deviceObject.string("model")?.take(64),
            )
        }
        return PeerRef(peerId, role, device)
    }

    // -----------------------------------------------------------------------
    // Outbound (receiver → server)
    // -----------------------------------------------------------------------

    fun join(
        role: Role,
        device: Device,
        capabilities: List<String> = emptyList(),
        id: String = MessageIds.next(),
    ): Envelope {
        val payload = LinkedHashMap<String, JsonValue>()
        payload["role"] = jsonString(role.wire)
        payload["device"] = device.toJson()
        if (capabilities.isNotEmpty()) {
            payload["capabilities"] = jsonArray(capabilities.map(::jsonString))
        }
        return Envelope.client("join", JsonValue.Obj(payload), id)
    }

    fun qr(action: QrAction, id: String = MessageIds.next()): Envelope =
        Envelope.client(
            "qr",
            jsonObject("action" to jsonString(action.wire)),
            id,
        )

    fun answer(sdp: String, id: String = MessageIds.next()): Envelope =
        Envelope.client(
            "answer",
            jsonObject(
                "sdp" to jsonObject(
                    "type" to jsonString("answer"),
                    "sdp" to jsonString(sdp),
                ),
            ),
            id,
        )

    /**
     * `candidate = null` is the end-of-candidates marker (protocol §6.7,
     * conformance #5). Passing a candidate object sends a trickled candidate.
     */
    fun ice(candidate: IceCandidate?, id: String = MessageIds.next()): Envelope {
        val payload = if (candidate == null) {
            jsonObject("candidate" to jsonNull())
        } else {
            val fields = LinkedHashMap<String, JsonValue>()
            fields["candidate"] = jsonString(candidate.candidate)
            candidate.sdpMid?.let { fields["sdpMid"] = jsonString(it) }
            candidate.sdpMLineIndex?.let { fields["sdpMLineIndex"] = jsonInt(it.toLong()) }
            candidate.usernameFragment?.let { fields["usernameFragment"] = jsonString(it) }
            jsonObject("candidate" to JsonValue.Obj(fields))
        }
        return Envelope.client("ice", payload, id)
    }

    fun bye(reason: String, id: String = MessageIds.next()): Envelope =
        Envelope.client("bye", jsonObject("reason" to jsonString(reason.take(64))), id)

    fun leave(id: String = MessageIds.next()): Envelope =
        Envelope.client("leave", JsonValue.Obj(emptyMap()), id)

    fun pong(t: Long?, id: String = MessageIds.next()): Envelope {
        val payload = if (t == null) JsonValue.Obj(emptyMap()) else jsonObject("t" to jsonInt(t))
        return Envelope.client("pong", payload, id)
    }

    fun ping(t: Long?, id: String = MessageIds.next()): Envelope {
        val payload = if (t == null) JsonValue.Obj(emptyMap()) else jsonObject("t" to jsonInt(t))
        return Envelope.client("ping", payload, id)
    }
}

data class Welcome(
    val peerId: String,
    val roomId: String?,
    val pin: String?,
    val code: String?,
    val qr: String?,
    val expiresIn: Long?,
    val rooms: List<RoomSummary>,
)

data class RoomSummary(
    val roomId: String,
    val name: String?,
    val platform: Platform?,
    val busy: Boolean,
    val pairing: List<String>,
)

data class PairResult(
    val ok: Boolean,
    val sessionId: String?,
    val roomId: String?,
    val peer: PeerRef?,
    val reason: String?,
    val attemptsRemaining: Int?,
    val retryAfterMs: Long?,
)

data class QrPayload(
    val uri: String,
    val roomId: String?,
    val code: String?,
    val pin: String?,
    val expiresAt: Long?,
)

data class PeerJoined(val sessionId: String?, val peer: PeerRef?)

data class PeerLeft(val sessionId: String?, val reason: PeerLeftReason?, val rawReason: String?)

enum class PeerLeftReason(val wire: String) {
    BYE("bye"),
    DISCONNECT("disconnect"),
    TIMEOUT("timeout"),
    ROOM_CLOSED("room-closed"),
    REPLACED("replaced");

    companion object {
        fun fromWire(value: String?): PeerLeftReason? = entries.firstOrNull { it.wire == value }
    }
}

data class ServerError(
    val code: ErrorCode?,
    val rawCode: String,
    val message: String?,
    val retryable: Boolean,
    val details: JsonValue.Obj?,
)

data class Offer(
    val sdp: String,
    val peer: PeerRef?,
    val video: Boolean?,
    val audio: Boolean?,
    val width: Int?,
    val height: Int?,
    val fps: Int?,
    val maxBitrateKbps: Int?,
) {
    val mediaSummary: String
        get() = buildList {
            if (width != null && height != null) add("${width}x$height")
            if (fps != null) add("${fps}fps")
            if (audio == true) add("audio")
        }.joinToString(" ").ifEmpty { "media" }
}

data class IceCandidate(
    val candidate: String,
    val sdpMid: String?,
    val sdpMLineIndex: Int?,
    val usernameFragment: String?,
)

sealed interface IcePayload {
    data class Candidate(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int?, val usernameFragment: String?) :
        IcePayload {
        fun toIceCandidate(): IceCandidate = IceCandidate(candidate, sdpMid, sdpMLineIndex, usernameFragment)
    }

    data object EndOfCandidates : IcePayload
}
