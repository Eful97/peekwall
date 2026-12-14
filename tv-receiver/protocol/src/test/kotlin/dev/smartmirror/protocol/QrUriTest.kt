package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Contract vectors copied from docs/SIGNALING_PROTOCOL.md §7.1 and §6.2. */
class QrUriTest {

    private val docUri =
        "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV"

    @Test
    fun `builds the exact §7_1 URI`() {
        val uri = QrUri.build(
            serverHost = "192.168.1.42",
            port = 8787,
            roomId = "A7K2",
            code = "9F3KQ2",
            name = "Living Room TV",
        )
        assertEquals(docUri, uri)
    }

    @Test
    fun `omits name when absent`() {
        val uri = QrUri.build("10.0.0.2", 8787, "A7K2", "9F3KQ2")
        assertEquals("smartmirror://pair?v=0.1&ip=10.0.0.2&port=8787&room=A7K2&code=9F3KQ2", uri)
    }

    @Test
    fun `parses the documented URI`() {
        val result = QrUri.parse(docUri)
        val target = (result as QrParseResult.Ok).target
        assertEquals("0.1", target.version)
        assertEquals("192.168.1.42", target.host)
        assertEquals(8787, target.port)
        assertEquals("A7K2", target.roomId)
        assertEquals("9F3KQ2", target.code)
        assertEquals("Living Room TV", target.name)
        assertEquals("ws://192.168.1.42:8787/ws", target.webSocketUrl)
    }

    @Test
    fun `round trips build then parse`() {
        val built = QrUri.build("192.168.1.42", 9000, "B8C3", "AB12CD", "Kitchen & TV")
        val target = (QrUri.parse(built) as QrParseResult.Ok).target
        assertEquals("Kitchen & TV", target.name)
        assertEquals(9000, target.port)
        assertEquals("AB12CD", target.code)
    }

    @Test
    fun `normalizes lowercase and ambiguous code characters`() {
        val parsed = QrUri.parse(
            "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9f3ko2",
        )
        val target = (parsed as QrParseResult.Ok).target
        assertEquals("9F3K02", target.code)
    }

    @Test
    fun `rejects a foreign scheme or authority`() {
        assertTrue(
            QrUri.parse("https://pair?v=0.1&ip=1.2.3.4&port=8787&room=A7K2&code=9F3KQ2")
                is QrParseResult.Invalid,
        )
        assertTrue(
            QrUri.parse("smartmirror://join?v=0.1&ip=1.2.3.4&port=8787&room=A7K2&code=9F3KQ2")
                is QrParseResult.Invalid,
        )
        assertTrue(QrUri.parse("not a uri") is QrParseResult.Invalid)
    }

    @Test
    fun `rejects a newer major version instead of downgrading`() {
        val result = QrUri.parse(
            "smartmirror://pair?v=1.0&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2",
        )
        assertTrue(result is QrParseResult.Invalid)
        assertTrue((result as QrParseResult.Invalid).reason.contains("Unsupported protocol version"))
    }

    @Test
    fun `rejects missing required parameters`() {
        for (param in listOf("v", "ip", "port", "room", "code")) {
            val uri = docUri.split("&").filterNot { it.contains("$param=") }.joinToString("&")
            val result = QrUri.parse(uri)
            assertTrue(result is QrParseResult.Invalid, "missing $param must be rejected")
        }
    }

    @Test
    fun `rejects malformed host port and code`() {
        assertTrue(
            QrUri.parse("smartmirror://pair?v=0.1&ip=192.168.1.999&port=8787&room=A7K2&code=9F3KQ2")
                is QrParseResult.Invalid,
        )
        assertTrue(
            QrUri.parse("smartmirror://pair?v=0.1&ip=192.168.1.42&port=70000&room=A7K2&code=9F3KQ2")
                is QrParseResult.Invalid,
        )
        assertTrue(
            QrUri.parse("smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=TOO-SHORT")
                is QrParseResult.Invalid,
        )
    }

    @Test
    fun `accepts an IPv6 literal and brackets it in the websocket URL`() {
        val uri = QrUri.build("[fe80::1]", 8787, "A7K2", "9F3KQ2")
        val target = (QrUri.parse(uri) as QrParseResult.Ok).target
        assertEquals("[fe80::1]", target.host)
        assertEquals("ws://[fe80::1]:8787/ws", target.webSocketUrl)
    }

    @Test
    fun `ignores unknown parameters and duplicate keys keep the first value`() {
        val parsed = QrUri.parse(
            "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2" +
                "&name=Living%20Room%20TV&future=1&name=Ignored",
        )
        val target = (parsed as QrParseResult.Ok).target
        assertEquals("Living Room TV", target.name)
    }

    @Test
    fun `encodes like encodeURIComponent`() {
        assertEquals("a%20b", QrUri.encodeComponent("a b"))
        assertEquals("-_.!~*'()", QrUri.encodeComponent("-_.!~*'()"))
        assertEquals("%C3%A8", QrUri.encodeComponent("è"))
        assertEquals("A7K2", QrUri.decodeComponent("A7K2"))
        assertEquals("Living Room TV", QrUri.decodeComponent("Living%20Room%20TV"))
    }

    @Test
    fun `normalizes room id casing`() {
        val parsed = QrUri.parse(
            "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=a7k2&code=9F3KQ2",
        )
        assertEquals("A7K2", (parsed as QrParseResult.Ok).target.roomId)
    }

    @Test
    fun `rejects ports outside the valid range when building`() {
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            QrUri.build("192.168.1.42", 0, "A7K2", "9F3KQ2")
        }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            QrUri.build("192.168.1.42", 65536, "A7K2", "9F3KQ2")
        }
    }

    @Test
    fun `keeps plus signs literal`() {
        val built = QrUri.build("192.168.1.42", 8787, "A7K2", "9F3KQ2", "A+B")
        assertTrue(built.contains("name=A%2BB"))
        assertEquals("A+B", (QrUri.parse(built) as QrParseResult.Ok).target.name)
    }

    @Test
    fun `protocol constants match Appendix B`() {
        assertEquals("0.1", Protocol.VERSION)
        assertEquals("smartmirror.v0.1", Protocol.SUBPROTOCOL)
        assertEquals(8787, Protocol.SIGNALING_PORT)
        assertEquals("/ws", Protocol.SIGNALING_PATH)
        assertEquals(262_144, Protocol.MAX_MESSAGE_BYTES)
    }

    @Test
    fun `missing name parses as null`() {
        val target = (QrUri.parse(
            "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2",
        ) as QrParseResult.Ok).target
        assertNull(target.name)
        assertNotNull(target.roomId)
        assertFalse(target.roomId.isEmpty())
    }
}
