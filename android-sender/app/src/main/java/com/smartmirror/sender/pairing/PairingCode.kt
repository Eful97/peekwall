package com.smartmirror.sender.pairing

/**
 * Crockford base32 identifiers used by the signaling server (§3).
 *
 * Alphabet: `0-9`, `A-Z` without `I`, `L`, `O`, `U`. Room ids are 4 chars, QR pairing
 * codes are 6. Codes are case-insensitive on the wire and normalized to uppercase by
 * both the server (`normalizeCode`) and this client.
 */
object PairingCode {
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val ROOM_LENGTH = 4
    const val CODE_LENGTH = 6

    private val ROOM_PATTERN = Regex("^[0-9A-HJKMNP-TV-Z]{$ROOM_LENGTH}$")
    private val CODE_PATTERN = Regex("^[0-9A-HJKMNP-TV-Z]{$CODE_LENGTH}$")

    /** Trim + uppercase. The server applies exactly this to `roomId`. */
    fun normalizeRoomId(input: String): String = input.trim().uppercase()

    /**
     * Uppercase, strip separators, resolve Crockford look-alikes — the same rules as
     * the server's `normalizeCode`, so a hand-typed code and a scanned one agree.
     */
    fun normalizeCode(input: String): String = input
        .trim()
        .uppercase()
        .replace(" ", "")
        .replace("-", "")
        .replace("O", "0")
        .replace("I", "1")
        .replace("L", "1")

    fun isValidRoomId(input: String): Boolean = ROOM_PATTERN.matches(normalizeRoomId(input))

    fun isValidCode(input: String): Boolean = CODE_PATTERN.matches(normalizeCode(input))
}
