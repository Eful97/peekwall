package com.smartmirror.sender.pairing

import com.smartmirror.sender.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPairingUriTest {

    private val documented =
        "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV"

    private fun success(raw: String): QrPairingUri {
        val result = QrPairingUriParser.parse(raw)
        assertTrue("expected success for $raw, got $result", result is QrParseResult.Success)
        return (result as QrParseResult.Success).uri
    }

    private fun failure(raw: String): QrParseError {
        val result = QrPairingUriParser.parse(raw)
        assertTrue("expected failure for $raw, got $result", result is QrParseResult.Failure)
        return (result as QrParseResult.Failure).error
    }

    @Test
    fun `parses the documented example`() {
        val uri = success(documented)
        assertEquals("0.1", uri.version)
        assertEquals("192.168.1.42", uri.host)
        assertEquals(8787, uri.port)
        assertEquals("A7K2", uri.roomId)
        assertEquals("9F3KQ2", uri.code)
        assertEquals("Living Room TV", uri.name)
        assertEquals("ws://192.168.1.42:8787/ws", uri.websocketUrl())
    }

    @Test
    fun `name is optional`() {
        val uri = success("smartmirror://pair?v=0.1&ip=10.0.0.7&port=9000&room=B8M3&code=AB12CD")
        assertEquals(null, uri.name)
        assertEquals(9000, uri.port)
    }

    @Test
    fun `code is case-insensitive and normalized`() {
        val uri = success("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2&code=9f3kq2")
        assertEquals("9F3KQ2", uri.code)
    }

    @Test
    fun `crockford lookalikes are normalized`() {
        // O -> 0, I/L -> 1 (the server's normalizeCode does the same).
        assertEquals("0F1KQ2", PairingCode.normalizeCode("oFIKQ2"))
        assertEquals("9F3KQ2", PairingCode.normalizeCode(" 9f-3k q2 "))
    }

    @Test
    fun `room id is uppercased`() {
        val uri = success("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=a7k2&code=9F3KQ2")
        assertEquals("A7K2", uri.roomId)
    }

    @Test
    fun `unknown parameters are ignored`() {
        val uri = success("$documented&future=1&utm_source=x")
        assertEquals("A7K2", uri.roomId)
    }

    @Test
    fun `ipv6 host is accepted and bracketed in the url`() {
        val uri = success("smartmirror://pair?v=0.1&ip=fe80::1&port=8787&room=A7K2&code=9F3KQ2")
        assertEquals("fe80::1", uri.host)
        assertEquals("ws://[fe80::1]:8787/ws", uri.websocketUrl())
    }

    @Test
    fun `same major future minor is accepted`() {
        val uri = success("smartmirror://pair?v=0.2&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2")
        assertEquals("0.2", uri.version)
    }

    @Test
    fun `rejects other schemes and hosts`() {
        assertEquals(QrParseError.NOT_SMARTMIRROR_URI, failure("https://example.com/pair?v=0.1"))
        assertEquals(QrParseError.NOT_SMARTMIRROR_URI, failure("smartmirror://other?v=0.1"))
        assertEquals(QrParseError.NOT_SMARTMIRROR_URI, failure(""))
    }

    @Test
    fun `rejects a different major version`() {
        assertEquals(
            QrParseError.UNSUPPORTED_VERSION,
            failure("smartmirror://pair?v=1.0&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.UNSUPPORTED_VERSION,
            failure("smartmirror://pair?v=0&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2"),
        )
    }

    @Test
    fun `reports which required parameter is missing`() {
        assertEquals(
            QrParseError.MISSING_PARAMETER,
            failure("smartmirror://pair?ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.MISSING_PARAMETER,
            failure("smartmirror://pair?v=0.1&port=8787&room=A7K2&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.MISSING_PARAMETER,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&room=A7K2&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.MISSING_PARAMETER,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.MISSING_PARAMETER,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2"),
        )
        assertEquals(QrParseError.MISSING_PARAMETER, failure("smartmirror://pair"))
    }

    @Test
    fun `rejects invalid ports`() {
        for (port in listOf("0", "70000", "abc", "-1")) {
            assertEquals(
                "port=$port",
                QrParseError.INVALID_PORT,
                failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=$port&room=A7K2&code=9F3KQ2"),
            )
        }
    }

    @Test
    fun `rejects invalid hosts`() {
        for (host in listOf("192.168.1.42%2F24", "http%3A%2F%2Fevil", "a%20b")) {
            assertEquals(
                "host=$host",
                QrParseError.INVALID_HOST,
                failure("smartmirror://pair?v=0.1&ip=$host&port=8787&room=A7K2&code=9F3KQ2"),
            )
        }
    }

    @Test
    fun `rejects malformed room and code`() {
        assertEquals(
            QrParseError.INVALID_ROOM,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.INVALID_ROOM,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7U2&code=9F3KQ2"),
        )
        assertEquals(
            QrParseError.INVALID_CODE,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ"),
        )
        assertEquals(
            QrParseError.INVALID_CODE,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQU"),
        )
    }

    @Test
    fun `build round-trips through parse`() {
        val raw = QrPairingUriParser.build(
            host = "192.168.1.42",
            port = Protocol.PORT,
            roomId = "A7K2",
            code = "9F3KQ2",
            name = "Living Room TV",
        )
        assertTrue(raw.startsWith("smartmirror://pair?"))
        assertTrue(raw.contains("name=Living%20Room%20TV"))

        val uri = success(raw)
        assertEquals("192.168.1.42", uri.host)
        assertEquals("Living Room TV", uri.name)
    }

    @Test
    fun `parses a percent-encoded name`() {
        val uri = success("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2&name=Cucina%20%E2%80%94%20TV")
        assertEquals("Cucina — TV", uri.name)
    }

    @Test
    fun `rejects malformed escapes`() {
        assertEquals(
            QrParseError.MALFORMED_URI,
            failure("smartmirror://pair?v=0.1&ip=10.0.0.7&port=8787&room=A7K2&code=9F3KQ2&name=%ZZ"),
        )
    }

    @Test
    fun `protocol websocket url matches the parsed target`() {
        val uri = success(documented)
        assertEquals(Protocol.websocketUrl(uri.host, uri.port), uri.websocketUrl())
    }
}
