package dev.smartmirror.protocol

/**
 * Constants and vocabulary of docs/SIGNALING_PROTOCOL.md v0.1 (Appendix B).
 * Mirrors server/src/protocol.ts so both sides speak the same dialect.
 */
object Protocol {
    const val VERSION = "0.1"
    const val MAJOR = 0
    const val SUBPROTOCOL = "smartmirror.v0.1"
    const val SIGNALING_PORT = 8787
    const val SIGNALING_PATH = "/ws"
    const val MAX_MESSAGE_BYTES = 262_144
    const val MAX_ID_LENGTH = 64

    const val QR_SCHEME = "smartmirror://pair"
    const val MDNS_SERVICE = "_smartmirror._tcp.local"

    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val HEARTBEAT_TIMEOUT_MS = 45_000L
    const val ROOM_TTL_UNPAIRED_MS = 300_000L
    const val ROOM_TTL_IDLE_MS = 120_000L
    const val PIN_MAX_ATTEMPTS = 5
    const val PIN_WINDOW_MS = 60_000L
    const val PIN_LOCKOUT_MS = 60_000L
    const val OFFER_DEADLINE_MS = 30_000L
    const val RECONNECT_GRACE_MS = 60_000L

    fun isSupportedVersion(version: String): Boolean =
        version.matches(Regex("^\\d+\\.[0-9]+$")) && version.substringBefore('.').toIntOrNull() == MAJOR
}

enum class Role(val wire: String) {
    SENDER("sender"),
    RECEIVER("receiver");

    companion object {
        fun fromWire(value: String?): Role? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * `device.platform` enum from protocol §6.1. Note there is intentionally no
 * `androidtv`: the frozen contract only allows android/ios/fireos/web, so the
 * Android TV flavor reports `android` and the Fire TV flavor reports `fireos`.
 */
enum class Platform(val wire: String) {
    ANDROID("android"),
    IOS("ios"),
    FIRE_OS("fireos"),
    WEB("web");

    companion object {
        fun fromWire(value: String?): Platform? = entries.firstOrNull { it.wire == value }
    }
}

enum class PairMethod(val wire: String) {
    PIN("pin"),
    QR("qr")
}

enum class QrAction(val wire: String) {
    REQUEST("request"),
    ROTATE("rotate")
}

/** Protocol §8. `fatal`/`closeCode` drive whether the receiver may keep the socket. */
enum class ErrorCode(
    val wire: String,
    val fatal: Boolean,
    val retryable: Boolean,
    val closeCode: Int? = null,
) {
    BAD_VERSION("BAD_VERSION", fatal = true, retryable = false, closeCode = 1008),
    BAD_MESSAGE("BAD_MESSAGE", fatal = false, retryable = false),
    UNKNOWN_TYPE("UNKNOWN_TYPE", fatal = false, retryable = false),
    TOO_LARGE("TOO_LARGE", fatal = true, retryable = false, closeCode = 1008),
    ROLE_CONFLICT("ROLE_CONFLICT", fatal = false, retryable = false),
    ROOM_NOT_FOUND("ROOM_NOT_FOUND", fatal = false, retryable = true),
    ROOM_BUSY("ROOM_BUSY", fatal = false, retryable = true),
    ALREADY_PAIRED("ALREADY_PAIRED", fatal = false, retryable = false),
    BAD_PIN("BAD_PIN", fatal = false, retryable = true),
    BAD_CODE("BAD_CODE", fatal = false, retryable = true),
    PIN_LOCKED("PIN_LOCKED", fatal = false, retryable = true),
    NOT_PAIRED("NOT_PAIRED", fatal = false, retryable = true),
    RATE_LIMITED("RATE_LIMITED", fatal = false, retryable = true),
    PEER_GONE("PEER_GONE", fatal = false, retryable = true),
    INTERNAL("INTERNAL", fatal = false, retryable = true);

    companion object {
        fun fromWire(value: String?): ErrorCode? = entries.firstOrNull { it.wire == value }
    }
}

object MessageTypes {
    val CLIENT: Set<String> = linkedSetOf(
        "join", "pair-pin", "qr", "create-offer", "answer", "ice", "bye", "ping", "pong", "leave",
    )

    val SERVER: Set<String> = linkedSetOf(
        "welcome", "pair-result", "qr-payload", "peer-joined", "peer-left", "error", "ping", "pong",
    )

    fun isKnown(type: String): Boolean = type in CLIENT || type in SERVER
}

/** Crockford base32 normalisation, identical to server/src/protocol.ts. */
object Codes {
    private val CROCKFORD = Regex("^[0-9A-HJKMNP-TV-Z]{6}$")

    fun normalize(input: String): String = input.trim()
        .uppercase()
        .replace(Regex("[\\s-]"), "")
        .replace("O", "0")
        .replace(Regex("[IL]"), "1")

    fun isValidCode(input: String): Boolean = CROCKFORD.matches(normalize(input))

    fun isValidRoomId(input: String): Boolean =
        input.length == 4 && input.all { it in '0'..'9' || (it in 'A'..'Z' && it !in "ILOU") }
}

class ProtocolException(message: String) : Exception(message)
