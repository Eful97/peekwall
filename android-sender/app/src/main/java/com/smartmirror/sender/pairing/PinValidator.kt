package com.smartmirror.sender.pairing

/**
 * PIN rules from the protocol (§3, §6.3) and the server's generator
 * (`server/src/rooms.ts`): four digits, 1000–9999, never a trivial value.
 *
 * The server is authoritative for comparison; this validator only prevents a user from
 * submitting something no server can ever issue, and produces useful UI copy.
 */
object PinValidator {
    const val LENGTH = 4

    private val FOUR_DIGITS = Regex("^\\d{$LENGTH}$")

    /** Mirrors `TRIVIAL_PINS` in server/src/rooms.ts. */
    private val TRIVIAL_PINS: Set<String> = setOf(
        "0000", "1111", "2222", "3333", "4444", "5555",
        "6666", "7777", "8888", "9999", "1234", "2345",
        "3456", "4567", "5678", "6789", "4321", "5432",
        "6543", "7654", "8765", "9876", "1212", "2121",
        "1122", "1221", "1010", "2020", "1001", "2002",
        "0101",
    )

    fun isWellFormed(pin: String): Boolean = FOUR_DIGITS.matches(pin)

    /** Server-side triviality: repeated digits, consecutive runs, known presets. */
    fun isTrivial(pin: String): Boolean {
        if (!isWellFormed(pin)) return true
        if (pin in TRIVIAL_PINS) return true
        val digits = pin.map { it - '0' }
        if (digits.all { it == digits[0] }) return true
        val ascending = digits.zipWithNext().all { (a, b) -> b == a + 1 }
        val descending = digits.zipWithNext().all { (a, b) -> b == a - 1 }
        return ascending || descending
    }

    /** Would the server ever issue this value? (`1000..9999` and not trivial.) */
    fun isIssueable(pin: String): Boolean {
        if (!isWellFormed(pin)) return false
        val value = pin.toInt()
        return value in 1000..9999 && !isTrivial(pin)
    }

    fun validate(pin: String): PinValidation {
        if (!isWellFormed(pin)) return PinValidation.NotFourDigits
        if (isTrivial(pin)) return PinValidation.Trivial
        return PinValidation.Valid
    }

    /** EditText helper: keep at most four digits, ignore everything else. */
    fun clampInput(input: String): String = input.filter(Char::isDigit).take(LENGTH)
}

sealed interface PinValidation {
    data object Valid : PinValidation
    data object NotFourDigits : PinValidation
    data object Trivial : PinValidation
}
