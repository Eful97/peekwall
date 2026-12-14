package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Envelope rules from docs/SIGNALING_PROTOCOL.md §3 and Appendix A. */
class EnvelopeTest {

    @Test
    fun `parses the documented join envelope`() {
        val raw = """
            {"v":"0.1","type":"join","id":"m-001","ts":1762754400000,
             "payload":{"role":"receiver","device":{"name":"Living Room TV","platform":"fireos",
             "appVersion":"0.1.0","model":"AFTKA"},"capabilities":["h264","vp8","opus","audio"]}}
        """.trimIndent()
        val envelope = (Envelope.parse(raw) as EnvelopeParseResult.Success).envelope
        assertEquals("0.1", envelope.v)
        assertEquals("join", envelope.type)
        assertEquals("m-001", envelope.id)
        assertEquals(1762754400000L, envelope.ts)
        assertTrue(envelope.knownType)
        assertEquals("receiver", envelope.payload.string("role"))
        assertNull(envelope.from)
    }

    @Test
    fun `parses relayed envelope with from and replyTo`() {
        val raw = """
            {"v":"0.1","type":"create-offer","id":"s-120","replyTo":"m-001",
             "from":{"peerId":"p_31ab0c42","role":"sender",
                     "device":{"name":"Pixel 8","platform":"android","appVersion":"0.1.0"}},
             "payload":{"sdp":{"type":"offer","sdp":"v=0\r\n…"}}}
        """.trimIndent()
        val envelope = (Envelope.parse(raw) as EnvelopeParseResult.Success).envelope
        assertEquals("s-120", envelope.id)
        assertEquals("m-001", envelope.replyTo)
        val from = assertNotNull(envelope.from)
        assertEquals("p_31ab0c42", from.peerId)
        assertEquals(Role.SENDER, from.role)
        assertEquals(Platform.ANDROID, from.device?.platform)
        assertEquals("Pixel 8", from.device?.name)
    }

    @Test
    fun `rejects a version major mismatch as fatal with close code 1008`() {
        val failure = Envelope.parse("""{"v":"1.0","type":"join","id":"m-1","payload":{}}""")
            as EnvelopeParseResult.Failure
        assertEquals(ErrorCode.BAD_VERSION, failure.code)
        assertTrue(failure.fatal)
        assertEquals(1008, failure.closeCode)
    }

    @Test
    fun `rejects invalid JSON as fatal with close code 1002`() {
        val failure = Envelope.parse("{oops") as EnvelopeParseResult.Failure
        assertEquals(ErrorCode.BAD_MESSAGE, failure.code)
        assertTrue(failure.fatal)
        assertEquals(1002, failure.closeCode)
    }

    @Test
    fun `rejects missing or malformed required fields`() {
        val cases = listOf(
            """{"type":"join","id":"m-1","payload":{}}""",
            """{"v":"0.1","id":"m-1","payload":{}}""",
            """{"v":"0.1","type":"join","payload":{}}""",
            """{"v":"0.1","type":"join","id":"m-1"}""",
            """{"v":"0.1","type":"join","id":"m 1","payload":{}}""",
            """{"v":"0.1","type":"Join!","id":"m-1","payload":{}}""",
            """{"v":"0.1","type":"join","id":"m-1","payload":[]}""",
            """{"v":"0.1","type":"join","id":"m-1","ts":-5,"payload":{}}""",
            """{"v":"0.1","type":"join","id":"m-1","ts":"now","payload":{}}""",
        )
        for (raw in cases) {
            assertTrue(Envelope.parse(raw) is EnvelopeParseResult.Failure, "should reject: $raw")
        }
    }

    @Test
    fun `ignores unknown fields for forward compatibility`() {
        val envelope = (Envelope.parse(
            """{"v":"0.1","type":"welcome","id":"s-1","payload":{},"futureField":{"a":1}}""",
        ) as EnvelopeParseResult.Success).envelope
        assertEquals("welcome", envelope.type)
    }

    @Test
    fun `unknown message types parse but are flagged unknown`() {
        val envelope = (Envelope.parse(
            """{"v":"0.1","type":"stats-tick","id":"s-9","payload":{}}""",
        ) as EnvelopeParseResult.Success).envelope
        assertFalse(envelope.knownType)
        assertTrue(MessageTypes.isKnown("ice"))
        assertFalse(MessageTypes.isKnown("stats"))
    }

    @Test
    fun `accepts fractional literals that are integral and rejects real fractions`() {
        assertTrue(
            Envelope.parse("""{"v":"0.1","type":"join","id":"m-1","ts":1000.0,"payload":{}}""")
                is EnvelopeParseResult.Success,
        )
        assertTrue(
            Envelope.parse("""{"v":"0.1","type":"join","id":"m-1","ts":1000.5,"payload":{}}""")
                is EnvelopeParseResult.Failure,
        )
    }

    @Test
    fun `rejects frames above the 256 KiB limit`() {
        val big = "x".repeat(Protocol.MAX_MESSAGE_BYTES + 10)
        val failure = Envelope.parse("""{"v":"0.1","type":"join","id":"m-1","payload":{"x":"$big"}}""")
            as EnvelopeParseResult.Failure
        assertEquals(ErrorCode.TOO_LARGE, failure.code)
    }

    @Test
    fun `client builder never emits from or replyTo`() {
        val envelope = Envelope.client(
            "join",
            jsonObject("role" to jsonString("receiver")),
            id = "m-42",
            ts = 1234,
        )
        val json = envelope.toJsonString()
        assertFalse(json.contains("\"from\""))
        assertFalse(json.contains("\"replyTo\""))
        assertTrue(json.contains("\"v\":\"0.1\""))
        assertEquals("m-42", envelope.id)
        assertTrue(envelope.id.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
    }

    @Test
    fun `generated message ids are unique and wire safe`() {
        val ids = (1..500).map { MessageIds.next() }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.matches(Regex("^[A-Za-z0-9_-]{1,64}$")) })
        assertTrue(ids.all { it.startsWith("m-") })
    }

    @Test
    fun `round trips an envelope through serialization`() {
        val original = (Envelope.parse(
            """{"v":"0.1","type":"pair-result","id":"s-110","replyTo":"m-010","ts":1762754400000,
                "payload":{"ok":true,"sessionId":"s_77c1e0aa","roomId":"A7K2"}}""",
        ) as EnvelopeParseResult.Success).envelope
        val reparsed = (Envelope.parse(original.toJsonString()) as EnvelopeParseResult.Success).envelope
        assertEquals(original, reparsed)
    }

    @Test
    fun `peer ref requires a well formed peer id and role`() {
        val envelope = (Envelope.parse(
            """{"v":"0.1","type":"peer-left","id":"s-1","from":{"peerId":"bogus","role":"sender"},"payload":{}}""",
        ) as EnvelopeParseResult.Success).envelope
        assertNull(envelope.from)
    }
}
