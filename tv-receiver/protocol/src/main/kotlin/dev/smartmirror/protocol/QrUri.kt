package dev.smartmirror.protocol

/**
 * `smartmirror://pair?...` URI builder/parser for protocol §7.1.
 *
 * The receiver builds the URI (and renders it as a QR code); senders parse it
 * and connect directly. Encoding matches JavaScript's `encodeURIComponent`
 * because that is what the reference server uses (§6.8), so a URI produced here
 * is byte-identical to the one the server would produce for the same room.
 */
object QrUri {

    /** Params in wire order: v, ip, port, room, code, name. */
    fun build(
        serverHost: String,
        port: Int,
        roomId: String,
        code: String,
        name: String? = null,
    ): String {
        require(serverHost.isNotBlank()) { "serverHost must not be blank" }
        require(port in 1..65535) { "port must be 1-65535" }
        require(roomId.isNotEmpty()) { "roomId must not be empty" }
        require(code.isNotEmpty()) { "code must not be empty" }
        require(name == null || name.length <= 64) { "name must be at most 64 chars" }

        val query = buildList {
            add("v" to Protocol.VERSION)
            add("ip" to serverHost)
            add("port" to port.toString())
            add("room" to roomId)
            add("code" to Codes.normalize(code))
            if (!name.isNullOrBlank()) add("name" to name)
        }.joinToString("&") { (key, value) -> "$key=${encodeComponent(value)}" }

        return "${Protocol.QR_SCHEME}?$query"
    }

    fun parse(uri: String): QrParseResult {
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return QrParseResult.Invalid("Not a URI (missing scheme)")

        val scheme = uri.substring(0, schemeEnd).lowercase()
        if (scheme != "smartmirror") {
            return QrParseResult.Invalid("Unexpected scheme '$scheme', expected 'smartmirror'")
        }

        val rest = uri.substring(schemeEnd + 3)
        val authority = rest.substringBefore('?', missingDelimiterValue = rest)
        val queryIndex = rest.indexOf('?')
        if (authority.lowercase() != "pair") {
            return QrParseResult.Invalid("Unexpected authority '$authority', expected 'pair'")
        }
        if (queryIndex < 0) return QrParseResult.Invalid("Missing query string")
        val query = rest.substring(queryIndex + 1)
        if (query.isEmpty()) return QrParseResult.Invalid("Empty query string")

        val params = parseQuery(query)
        val version = params["v"] ?: return QrParseResult.Invalid("Missing 'v'")
        if (!version.matches(Regex("^\\d+\\.[0-9]+$"))) {
            return QrParseResult.Invalid("Malformed 'v' value '$version'")
        }
        if (!Protocol.isSupportedVersion(version)) {
            return QrParseResult.Invalid("Unsupported protocol version '$version'")
        }

        val host = params["ip"]?.takeIf { it.isNotBlank() }
            ?: return QrParseResult.Invalid("Missing 'ip'")
        if (!isValidHost(host)) return QrParseResult.Invalid("Malformed 'ip' value '$host'")

        val portText = params["port"] ?: return QrParseResult.Invalid("Missing 'port'")
        if (!portText.matches(Regex("^[0-9]{1,5}$"))) {
            return QrParseResult.Invalid("Malformed 'port' value '$portText'")
        }
        val port = portText.toInt()
        if (port !in 1..65535) return QrParseResult.Invalid("'port' out of range: $port")

        val roomId = params["room"]?.takeIf { it.isNotBlank() }
            ?: return QrParseResult.Invalid("Missing 'room'")
        if (roomId.length > 16) return QrParseResult.Invalid("'room' is too long")

        val codeText = params["code"]?.takeIf { it.isNotBlank() }
            ?: return QrParseResult.Invalid("Missing 'code'")
        val code = Codes.normalize(codeText)
        if (!Codes.isValidCode(code)) return QrParseResult.Invalid("Malformed 'code' value '$codeText'")

        val name = params["name"]?.takeIf { it.isNotBlank() }?.take(64)

        return QrParseResult.Ok(PairTarget(version, host, port, roomId.uppercase(), code, name))
    }

    /** First occurrence wins, duplicate/unknown params are ignored (forward compatible). */
    private fun parseQuery(query: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = decodeComponent(pair.substringBefore('='))
            val value = if (pair.contains('=')) decodeComponent(pair.substringAfter('=')) else ""
            result.putIfAbsent(key, value)
        }
        return result
    }

    /** RFC 3986 unreserved + JS `encodeURIComponent`'s extra unescaped set. */
    fun encodeComponent(value: String): String {
        val builder = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val char = (byte.toInt() and 0xFF).toChar()
            if (char.isLetterOrDigit() && char.code < 0x80 || char in "-_.!~*'()") {
                builder.append(char)
            } else {
                builder.append('%')
                builder.append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
        return builder.toString()
    }

    fun decodeComponent(value: String): String {
        val bytes = ArrayList<Byte>(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%' && index + 2 < value.length) {
                val hex = value.substring(index + 1, index + 3)
                val decoded = hex.toIntOrNull(16)
                if (decoded == null) {
                    bytes.add(char.code.toByte())
                    index++
                    continue
                }
                bytes.add(decoded.toByte())
                index += 3
            } else {
                // `+` is intentionally NOT treated as a space: the contract
                // mandates percent-encoding, so `+` is a literal plus.
                bytes.add(char.code.toByte())
                index++
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun isValidHost(host: String): Boolean {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.length > 2 && host.substring(1, host.length - 1).contains(':')
        }
        val octets = host.split('.')
        if (octets.size != 4) return false
        return octets.all { octet ->
            octet.isNotEmpty() && octet.length <= 3 && octet.all { it in '0'..'9' } &&
                octet.toInt() in 0..255 && (octet == "0" || !octet.startsWith("0"))
        }
    }
}

data class PairTarget(
    val version: String,
    val host: String,
    val port: Int,
    val roomId: String,
    val code: String,
    val name: String?,
) {
    val webSocketUrl: String
        get() {
            val hostPart = if (host.startsWith("[") || !host.contains(':')) host else "[$host]"
            return "ws://$hostPart:$port${Protocol.SIGNALING_PATH}"
        }
}

sealed interface QrParseResult {
    data class Ok(val target: PairTarget) : QrParseResult

    data class Invalid(val reason: String) : QrParseResult
}
