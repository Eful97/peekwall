package dev.smartmirror.protocol

import java.security.SecureRandom

/** One connected socket, as the hub sees it. */
interface HubPeer {
    /** Only a loopback peer (the TV itself) may act as receiver. */
    val isLoopback: Boolean
    fun send(text: String)
    fun close(code: Int, reason: String)
}

/**
 * The signaling server of docs/SIGNALING_PROTOCOL.md, reduced to what a TV needs when it
 * hosts the server itself: one receiver, one room, no TTL. Same wire behaviour as
 * server/src/server.ts.
 */
class SignalingHub(
    private val serverName: String = "Peekwall TV",
    private val clock: () -> Long = System::currentTimeMillis,
    /** Pairing URI for the given room id and code, or null if the address is unknown. */
    private val qrUri: (String, String) -> String? = { _, _ -> null },
    /** Runs a task after a delay in milliseconds; used for the offer deadline. */
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    private class Session(val peer: HubPeer) {
        val id = "p_" + hex(8)
        var role: Role? = null
        var device: Device? = null
        fun ref() = PeerRef(id, role!!, device)
    }

    private class Room(val receiver: Session) {
        val id = chars(4)
        var pin = newPin()
        var code = chars(6)
        var sender: Session? = null
        var sessionId: String? = null
        var offered = false
        var lockedUntil = 0L
        val failures = ArrayList<Long>()

        fun rotate() {
            pin = newPin()
            code = chars(6)
            failures.clear()
            lockedUntil = 0L
        }
    }

    private val sessions = HashMap<HubPeer, Session>()
    private var room: Room? = null

    @Synchronized
    fun onOpen(peer: HubPeer) {
        sessions[peer] = Session(peer)
    }

    @Synchronized
    fun onClose(peer: HubPeer) {
        val session = sessions.remove(peer) ?: return
        val current = room ?: return
        if (session === current.receiver) {
            current.sender?.let { peerLeft(it, current.sessionId, PeerLeftReason.DISCONNECT) }
            room = null
        } else if (session === current.sender) {
            // The phone dropped: keep the room, so the same PIN/QR still works.
            val sessionId = current.sessionId
            current.sender = null
            current.sessionId = null
            peerLeft(current.receiver, sessionId, PeerLeftReason.DISCONNECT)
        }
    }

    @Synchronized
    fun onMessage(peer: HubPeer, text: String) {
        val session = sessions[peer] ?: return
        val message = when (val parsed = Envelope.parse(text)) {
            is EnvelopeParseResult.Failure -> {
                error(session, parsed.code, parsed.message, null)
                parsed.closeCode?.let { peer.close(it, parsed.code.wire.lowercase()) }
                return
            }
            is EnvelopeParseResult.Success -> parsed.envelope
        }
        if (message.type !in MessageTypes.CLIENT) {
            return error(session, ErrorCode.UNKNOWN_TYPE, "Unsupported message type", message.id)
        }
        if ((session.role == null) != (message.type == "join")) {
            return error(session, ErrorCode.BAD_MESSAGE, "join must be the first message, once", message.id)
        }
        when (message.type) {
            "join" -> join(session, message)
            "pair-pin" -> pair(session, message)
            "qr" -> qr(session, message)
            "create-offer" -> {
                room?.let { if (it.sender === session) it.offered = true }
                relay(session, message, Role.SENDER)
            }
            "answer" -> relay(session, message, Role.RECEIVER)
            "ice" -> relay(session, message, null)
            "bye" -> if (!end(session)) error(session, ErrorCode.NOT_PAIRED, "No room", message.id)
            "leave" -> {
                end(session)
                peer.close(1000, "leave")
            }
            "ping" -> send(session, "pong", jsonObjectOfNotNull("t" to message.payload["t"]), message.id)
        }
    }

    private fun join(session: Session, message: Envelope) {
        val role = Role.fromWire(message.payload.string("role"))
        val device = message.payload.obj("device")?.let(::device)
        if (role == null || device == null) {
            return error(session, ErrorCode.BAD_MESSAGE, "join needs role and device", message.id)
        }
        if (role == Role.RECEIVER && !session.peer.isLoopback) {
            return error(session, ErrorCode.ROLE_CONFLICT, "This TV is the receiver", message.id)
        }
        session.role = role
        session.device = device
        val fields = linkedMapOf<String, JsonValue>(
            "peerId" to jsonString(session.id),
            "expiresIn" to jsonInt(Protocol.ROOM_TTL_UNPAIRED_MS / 1000),
            "server" to jsonObject("name" to jsonString(serverName), "version" to jsonString(Protocol.VERSION)),
        )
        if (role == Role.RECEIVER) {
            // A new receiver socket replaces the old room, whichever closes first.
            room?.let { old -> old.sender?.let { peerLeft(it, old.sessionId, PeerLeftReason.ROOM_CLOSED) } }
            val created = Room(session)
            room = created
            fields["roomId"] = jsonString(created.id)
            fields["pin"] = jsonString(created.pin)
            fields["code"] = jsonString(created.code)
            qrUri(created.id, created.code)?.let { fields["qr"] = jsonString(it) }
        } else {
            fields["roomId"] = jsonNull()
            fields["rooms"] = jsonArray(
                listOfNotNull(room).map {
                    jsonObject(
                        "roomId" to jsonString(it.id),
                        "name" to jsonString(it.receiver.device!!.name),
                        "platform" to jsonString(it.receiver.device!!.platform.wire),
                        "busy" to jsonBool(it.sender != null),
                        "pairing" to jsonArray(listOf(jsonString("qr"), jsonString("pin"))),
                    )
                },
            )
        }
        send(session, "welcome", JsonValue.Obj(fields), message.id)
    }

    private fun pair(session: Session, message: Envelope) {
        if (session.role != Role.SENDER) {
            return error(session, ErrorCode.ROLE_CONFLICT, "Only a sender may pair", message.id)
        }
        val byPin = message.payload.string("method") != "qr"
        val supplied = message.payload.string(if (byPin) "pin" else "code")
        val current = room
        val now = clock()

        fun fail(reason: ErrorCode, attempts: Int? = null, retryAfterMs: Long? = null) = send(
            session,
            "pair-result",
            jsonObjectOfNotNull(
                "ok" to jsonBool(false),
                "reason" to jsonString(reason.wire),
                "attemptsRemaining" to attempts?.let { jsonInt(it.toLong()) },
                "retryAfterMs" to retryAfterMs?.let(::jsonInt),
            ),
            message.id,
        )

        if (current == null || !current.id.equals(message.payload.string("roomId")?.trim(), ignoreCase = true)) {
            return fail(ErrorCode.ROOM_NOT_FOUND)
        }
        if (current.sender != null) return fail(ErrorCode.ALREADY_PAIRED)
        if (current.lockedUntil > now) return fail(ErrorCode.PIN_LOCKED, 0, current.lockedUntil - now)

        val matched = supplied != null &&
            (if (byPin) supplied == current.pin else Codes.normalize(supplied) == current.code)
        if (!matched) {
            current.failures.removeAll { it <= now - Protocol.PIN_WINDOW_MS }
            current.failures.add(now)
            val remaining = Protocol.PIN_MAX_ATTEMPTS - current.failures.size
            if (remaining > 0) return fail(if (byPin) ErrorCode.BAD_PIN else ErrorCode.BAD_CODE, remaining, 0)
            current.rotate()
            current.lockedUntil = now + Protocol.PIN_LOCKOUT_MS
            sendQr(current, null)
            fail(ErrorCode.PIN_LOCKED, 0, Protocol.PIN_LOCKOUT_MS)
            return error(current.receiver, ErrorCode.PIN_LOCKED, "Too many attempts", null, Protocol.PIN_LOCKOUT_MS)
        }

        current.failures.clear()
        current.sender = session
        val sessionId = "s_" + hex(8)
        current.sessionId = sessionId
        current.offered = false
        schedule(Protocol.OFFER_DEADLINE_MS) { expireOffer(sessionId) }

        fun result(other: Session) = jsonObject(
            "ok" to jsonBool(true),
            "sessionId" to jsonString(sessionId),
            "roomId" to jsonString(current.id),
            "peer" to peerJson(other.ref()),
            "offerDeadlineMs" to jsonInt(Protocol.OFFER_DEADLINE_MS),
        )
        send(session, "pair-result", result(current.receiver), message.id)
        send(current.receiver, "pair-result", result(session), null)
        send(
            current.receiver,
            "peer-joined",
            jsonObject("sessionId" to jsonString(sessionId), "peer" to peerJson(session.ref())),
            null,
        )
    }

    /** A phone that pairs but never starts the video must not keep the TV busy. */
    @Synchronized
    private fun expireOffer(sessionId: String) {
        val current = room ?: return
        val sender = current.sender ?: return
        if (current.sessionId != sessionId || current.offered) return
        current.sender = null
        current.sessionId = null
        error(sender, ErrorCode.NOT_PAIRED, "Offer deadline elapsed before create-offer", null)
        peerLeft(current.receiver, sessionId, PeerLeftReason.TIMEOUT)
    }

    private fun qr(session: Session, message: Envelope) {
        val current = room
        if (current == null || current.receiver !== session) {
            return error(session, ErrorCode.ROOM_NOT_FOUND, "No room", message.id)
        }
        if (current.sender != null) return error(session, ErrorCode.ALREADY_PAIRED, "Paired", message.id)
        if (message.payload.string("action") == "rotate") current.rotate()
        sendQr(current, message.id)
    }

    private fun sendQr(current: Room, replyTo: String?) = send(
        current.receiver,
        "qr-payload",
        jsonObjectOfNotNull(
            "uri" to jsonString(qrUri(current.id, current.code).orEmpty()),
            "roomId" to jsonString(current.id),
            "code" to jsonString(current.code),
            "pin" to jsonString(current.pin),
        ),
        replyTo,
    )

    /** Opaque relay of SDP/ICE between the two paired sockets. */
    private fun relay(session: Session, message: Envelope, only: Role?) {
        if (only != null && session.role != only) {
            return error(session, ErrorCode.ROLE_CONFLICT, "Wrong role for ${message.type}", message.id)
        }
        val current = room
        val other = when {
            current?.sender == null -> null
            session === current.receiver -> current.sender
            session === current.sender -> current.receiver
            else -> null
        } ?: return error(session, ErrorCode.NOT_PAIRED, "Not paired", message.id)
        send(other, message.type, message.payload, null, session.ref())
    }

    /** bye/leave from either side ends the room; the TV then asks for a new one. */
    private fun end(session: Session): Boolean {
        val current = room ?: return false
        if (session !== current.receiver && session !== current.sender) return false
        val other = if (session === current.receiver) current.sender else current.receiver
        other?.let { peerLeft(it, current.sessionId, PeerLeftReason.BYE) }
        room = null
        return true
    }

    private fun peerLeft(to: Session, sessionId: String?, reason: PeerLeftReason) = send(
        to,
        "peer-left",
        jsonObjectOfNotNull("reason" to jsonString(reason.wire), "sessionId" to sessionId?.let(::jsonString)),
        null,
    )

    private fun error(
        to: Session,
        code: ErrorCode,
        text: String,
        replyTo: String?,
        retryAfterMs: Long? = null,
    ) = send(
        to,
        "error",
        jsonObjectOfNotNull(
            "code" to jsonString(code.wire),
            "message" to jsonString(text),
            "retryable" to jsonBool(code.retryable),
            "details" to retryAfterMs?.let { jsonObject("retryAfterMs" to jsonInt(it)) },
        ),
        replyTo,
    )

    private fun send(
        to: Session,
        type: String,
        payload: JsonValue.Obj,
        replyTo: String?,
        from: PeerRef? = null,
    ) = to.peer.send(
        Envelope(
            v = Protocol.VERSION,
            type = type,
            id = MessageIds.next(),
            payload = payload,
            ts = clock(),
            replyTo = replyTo,
            from = from,
        ).toJsonString(),
    )

    private fun peerJson(ref: PeerRef) = jsonObjectOfNotNull(
        "peerId" to jsonString(ref.peerId),
        "role" to jsonString(ref.role.wire),
        "device" to ref.device?.toJson(),
    )

    private fun device(json: JsonValue.Obj): Device? = runCatching {
        Device(
            name = json.string("name")!!,
            platform = Platform.fromWire(json.string("platform"))!!,
            appVersion = json.string("appVersion")!!,
            model = json.string("model"),
        )
    }.getOrNull()

    private fun jsonObjectOfNotNull(vararg fields: Pair<String, JsonValue?>) = JsonValue.Obj(
        fields.mapNotNull { (key, value) -> value?.let { key to it } }.toMap(),
    )

    private companion object {
        /** Crockford base32: no I, L, O, U. */
        const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val random = SecureRandom()

        fun chars(length: Int) = String(CharArray(length) { ALPHABET[random.nextInt(ALPHABET.length)] })

        fun hex(length: Int) = String(CharArray(length) { "0123456789abcdef"[random.nextInt(16)] })

        /** 4 digits, not all equal and not a 1234/4321 run. */
        fun newPin(): String {
            while (true) {
                val pin = (1000 + random.nextInt(9000)).toString()
                val steps = pin.zipWithNext { a, b -> b - a }.toSet()
                if (steps != setOf(0) && steps != setOf(1) && steps != setOf(-1)) return pin
            }
        }
    }
}
