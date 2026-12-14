package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonTest {

    @Test
    fun `parses nested objects arrays and scalars`() {
        val value = Json.parse(
            """{"a":1,"b":[true,false,null,"x"],"c":{"d":-2.5e3},"e":""}""",
        ) as JsonValue.Obj
        assertEquals(1L, (value["a"] as JsonValue.Num).integralValue())
        val array = value.array("b")!!.items
        assertEquals(4, array.size)
        assertEquals(true, (array[0] as JsonValue.Bool).value)
        assertEquals(JsonValue.Null, array[2])
        assertEquals("x", (array[3] as JsonValue.Str).value)
        assertEquals(-2500.0, (value.obj("c")!!["d"] as JsonValue.Num).asDouble(), 0.0001)
        assertEquals("", (value["e"] as JsonValue.Str).value)
    }

    @Test
    fun `decodes string escapes including unicode surrogate pairs`() {
        val value = Json.parse("""{"s":"a\"b\\c\n\t\u0041\uD83D\uDE00"}""") as JsonValue.Obj
        assertEquals("a\"b\\c\n\tA\uD83D\uDE00", value.string("s"))
    }

    @Test
    fun `rejects trailing garbage`() {
        assertThrows<JsonException> { Json.parse("""{"a":1} x""") }
    }

    @Test
    fun `rejects unquoted keys and trailing commas`() {
        assertThrows<JsonException> { Json.parse("{a:1}") }
        assertThrows<JsonException> { Json.parse("""{"a":1,}""") }
    }

    @Test
    fun `rejects invalid numbers and bare control characters`() {
        assertThrows<JsonException> { Json.parse("""{"a":01}""") }
        assertThrows<JsonException> { Json.parse("""{"a":1.}""") }
        assertThrows<JsonException> { Json.parse("{\"a\":\"line\nbreak\"}") }
    }

    @Test
    fun `round trips a message shaped document`() {
        val source = jsonObject(
            "v" to jsonString("0.1"),
            "type" to jsonString("join"),
            "id" to jsonString("m-001"),
            "payload" to jsonObject(
                "role" to jsonString("receiver"),
                "device" to jsonObject(
                    "name" to jsonString("Living Room TV"),
                    "platform" to jsonString("fireos"),
                    "appVersion" to jsonString("0.1.0"),
                ),
            ),
        )
        val text = Json.write(source)
        assertEquals(source, Json.parse(text))
        assertTrue(text.startsWith("""{"v":"0.1","type":"join","id":"m-001","payload":{"""))
    }

    @Test
    fun `distinguishes integral and fractional numbers`() {
        assertTrue((Json.parse("1000") as JsonValue.Num).isIntegral())
        assertTrue((Json.parse("1000.0") as JsonValue.Num).isIntegral())
        assertNull((Json.parse("1000.5") as JsonValue.Num).integralValue())
        assertEquals(0L, (Json.parse("0") as JsonValue.Num).integralValue())
    }

    @Test
    fun `rejects excessive nesting`() {
        val deep = "[".repeat(80) + "]".repeat(80)
        assertThrows<JsonException> { Json.parse(deep) }
    }

    @Test
    fun `escapes control characters when writing`() {
        val written = Json.write(jsonObject("s" to jsonString("a\u0001b\n\"c\"")))
        assertEquals("""{"s":"a\u0001b\n\"c\""}""", written)
        assertNotNull(Json.parse(written))
    }
}
