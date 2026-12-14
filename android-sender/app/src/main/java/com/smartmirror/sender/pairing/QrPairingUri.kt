package com.smartmirror.sender.pairing

import com.smartmirror.sender.protocol.Protocol
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Decoded `smartmirror://pair?...` URI (§7.1).
 *
 * The QR payload is self-describing: scanning needs no server round trip. The sender
 * connects to [host]:[port], joins as sender, then sends
 * `pair-pin {method:"qr", roomId, code}`.
 */
data class QrPairingUri(
    val version: String,
    val host: String,
    val port: Int,
    val roomId: String,
    val code: String,
    val name: String? = null,
) {
    fun websocketUrl(): String = Protocol.websocketUrl(host, port)
}

sealed interface QrParseResult {
    data class Success(val uri: QrPairingUri) : QrParseResult
    data class Failure(val error: QrParseError, val detail: String? = null) : QrParseResult
}

enum class QrParseError {
    NOT_SMARTMIRROR_URI,
    MALFORMED_URI,
    UNSUPPORTED_VERSION,
    MISSING_PARAMETER,
    INVALID_HOST,
    INVALID_PORT,
    INVALID_ROOM,
    INVALID_CODE,
}

/**
 * Parser for the pairing URI. Pure Kotlin (no Android, no network) so it is covered by
 * JVM unit tests.
 *
 * Validation mirrors §7.1: `v` (same major), `ip`, `port`, `room`, `code` are required;
 * `name` is optional; unknown parameters are ignored and must never break pairing.
 */
object QrPairingUriParser {
    const val SCHEME = "smartmirror"
    const val HOST = "pair"

    private val VERSION_PATTERN = Regex("^\\d+\\.[0-9]+$")
    private val PORT_PATTERN = Regex("^\\d{1,5}$")

    fun parse(raw: String?): QrParseResult {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            return QrParseResult.Failure(QrParseError.NOT_SMARTMIRROR_URI, "empty payload")
        }

        val uri = try {
            URI(text)
        } catch (exception: Exception) {
            return QrParseResult.Failure(QrParseError.MALFORMED_URI, exception.message)
        }

        if (!SCHEME.equals(uri.scheme, ignoreCase = true) ||
            !HOST.equals(uri.host, ignoreCase = true)
        ) {
            return QrParseResult.Failure(
                QrParseError.NOT_SMARTMIRROR_URI,
                "expected $SCHEME://$HOST",
            )
        }

        val rawQuery = uri.rawQuery
        if (rawQuery.isNullOrEmpty()) {
            return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "query")
        }

        val params = try {
            parseQuery(rawQuery)
        } catch (exception: IllegalArgumentException) {
            return QrParseResult.Failure(QrParseError.MALFORMED_URI, exception.message)
        }

        fun required(key: String): String? = params[key]?.takeIf { it.isNotBlank() }

        val version = required("v")
            ?: return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "v")
        if (!VERSION_PATTERN.matches(version)) {
            return QrParseResult.Failure(QrParseError.UNSUPPORTED_VERSION, version)
        }
        if (!Protocol.isSupportedVersion(version)) {
            // §11: refuse a protocol version this build does not implement; never downgrade.
            return QrParseResult.Failure(QrParseError.UNSUPPORTED_VERSION, version)
        }

        val host = required("ip")
            ?: return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "ip")
        if (!isValidHost(host)) {
            return QrParseResult.Failure(QrParseError.INVALID_HOST, host)
        }

        val portText = required("port")
            ?: return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "port")
        val port = if (PORT_PATTERN.matches(portText)) portText.toIntOrNull() else null
        if (port == null || port !in 1..65535) {
            return QrParseResult.Failure(QrParseError.INVALID_PORT, portText)
        }

        val roomText = required("room")
            ?: return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "room")
        val roomId = PairingCode.normalizeRoomId(roomText)
        if (!PairingCode.isValidRoomId(roomId)) {
            return QrParseResult.Failure(QrParseError.INVALID_ROOM, roomText)
        }

        val codeText = required("code")
            ?: return QrParseResult.Failure(QrParseError.MISSING_PARAMETER, "code")
        val code = PairingCode.normalizeCode(codeText)
        if (!PairingCode.isValidCode(code)) {
            return QrParseResult.Failure(QrParseError.INVALID_CODE, codeText)
        }

        return QrParseResult.Success(
            QrPairingUri(
                version = version,
                host = host,
                port = port,
                roomId = roomId,
                code = code,
                name = params["name"]?.takeIf { it.isNotBlank() },
            ),
        )
    }

    /**
     * Builder used by tests and by any future "show my QR" flow. Mirrors the server's
     * `buildQrUri` (percent-encoding, `%20` for spaces, not `+`).
     */
    fun build(
        host: String,
        port: Int = Protocol.PORT,
        roomId: String,
        code: String,
        name: String? = null,
        version: String = Protocol.VERSION,
    ): String {
        val pairs = buildList {
            add("v" to version)
            add("ip" to host)
            add("port" to port.toString())
            add("room" to roomId)
            add("code" to code)
            if (!name.isNullOrEmpty()) add("name" to name)
        }
        val query = pairs.joinToString("&") { (key, value) ->
            "$key=${encode(value)}"
        }
        return "$SCHEME://$HOST?$query"
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val separator = part.indexOf('=')
            val key = if (separator >= 0) part.substring(0, separator) else part
            val value = if (separator >= 0) part.substring(separator + 1) else ""
            val decodedKey = decode(key)
            val decodedValue = decode(value)
            // Duplicate keys: first occurrence wins, so a hostile suffix cannot override
            // a legitimate prefix. Servers never emit duplicates.
            result.putIfAbsent(decodedKey, decodedValue)
        }
        return result
    }

    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 64) return false
        if (host.any { it.isWhitespace() }) return false
        // IPv6 literals contain ':' which is legitimate here; everything else is not.
        val forbidden = charArrayOf('/', '@', '?', '#', '\\')
        if (host.any { it in forbidden }) return false
        return true
    }
}
