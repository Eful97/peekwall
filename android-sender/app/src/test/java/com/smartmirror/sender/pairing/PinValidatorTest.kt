package com.smartmirror.sender.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinValidatorTest {

    @Test
    fun `accepts a pin the server can issue`() {
        assertTrue(PinValidator.isWellFormed("4821"))
        assertTrue(PinValidator.isIssueable("4821"))
        assertEquals(PinValidation.Valid, PinValidator.validate("4821"))
    }

    @Test
    fun `requires exactly four digits`() {
        for (value in listOf("", "4", "482", "48210", "48a1", " 4821", "-482", "4821 ")) {
            assertFalse("should reject '$value'", PinValidator.isWellFormed(value))
            assertEquals(PinValidation.NotFourDigits, PinValidator.validate(value))
        }
    }

    @Test
    fun `mirrors the server trivial pin rules`() {
        for (value in listOf("0000", "1111", "9999", "1234", "4321", "1212", "2121", "1122", "0101")) {
            assertTrue("should be trivial: $value", PinValidator.isTrivial(value))
            assertEquals(PinValidation.Trivial, PinValidator.validate(value))
        }
    }

    @Test
    fun `rejects repeated and consecutive digits even outside the preset list`() {
        assertTrue(PinValidator.isTrivial("5555")) // repeated
        assertTrue(PinValidator.isTrivial("2345")) // ascending
        assertTrue(PinValidator.isTrivial("9876")) // descending
    }

    @Test
    fun `non-trivial four digit pins are not trivial`() {
        for (value in listOf("4821", "7355", "9021", "1379")) {
            assertFalse("should not be trivial: $value", PinValidator.isTrivial(value))
        }
    }

    @Test
    fun `issueable requires the 1000-9999 range`() {
        assertFalse(PinValidator.isIssueable("0999"))
        assertFalse(PinValidator.isIssueable("0101"))
        assertTrue(PinValidator.isIssueable("1000"))
        assertFalse(PinValidator.isIssueable("1234")) // in range but trivial
    }

    @Test
    fun `clamp input keeps at most four digits`() {
        assertEquals("1234", PinValidator.clampInput("a1b2c3d4"))
        assertEquals("12", PinValidator.clampInput("12"))
        assertEquals("", PinValidator.clampInput("abcd"))
    }
}
