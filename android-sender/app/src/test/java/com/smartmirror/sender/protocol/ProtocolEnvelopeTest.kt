package com.smartmirror.sender.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolEnvelopeTest {

    @Test
    fun `encode emits v type id ts and payload`() {
        val payload = JSONObject().put("role", "sender")
        val raw = EnvelopeCodec.encode("join", payload, id = "m-001", ts = 1762754400000L)

        val json = JSONObject(raw)
        assertEquals("0.1", json.getString("v"))
        assertEquals("join", json.getString("type"))
        assertEquals("m-001", json.getString("id"))
        assertEquals(1762754400000L, json.getLong("ts"))
        assertEquals("sender", json.getJSONObject("payload").getString("role"))
    }

    @Test
    fun `encode omits ts when null`() {
        val raw = EnvelopeCodec.encode("ping", JSONObject(), id = "m-002", ts = null)
        assertTrue(!JSONObject(raw).has("ts"))
    }

    @Test
    fun `generated ids are valid and unique`() {
        val ids = HashSet<String>()
        repeat(1_000) {
            val id = MessageIds.next()
            assertTrue("id too long: $id", id.length in 1..64)
            assertTrue("bad charset: $id", EnvelopeCodec.isValidId(id))
            assertTrue("duplicate: $id", ids.add(id))
        }
    }

    @Test
    fun `decode round-trips a client message`() {
        val payload = ClientMessages.pairPin("A7K2", "4821")
        val raw = EnvelopeCodec.encode("pair-pin", payload, id = "m-010", ts = 1L)
        val envelope = EnvelopeCodec.decode(raw)

        assertNotNull(envelope)
        requireNotNull(envelope)
        assertEquals("0.1", envelope.v)
        assertEquals("pair-pin", envelope.type)
        assertEquals("m-010", envelope.id)
        assertEquals(1L, envelope.ts)
        assertEquals("pin", envelope.payload.getString("method"))
        assertEquals("A7K2", envelope.payload.getString("roomId"))
        assertEquals("4821", envelope.payload.getString("pin"))
    }

    @Test
    fun `decode ignores unknown envelope and payload fields`() {
        val raw = """
            {"v":"0.1","type":"welcome","id":"s-1","seq":42,"payload":{"peerId":"p_1","future":"x"}}
        """.trimIndent()
        val envelope = EnvelopeCodec.decode(raw)
        assertNotNull(envelope)
        assertEquals("p_1", envelope!!.payload.getString("peerId"))
        assertEquals("x", envelope.payload.getString("future"))
    }

    @Test
    fun `decode rejects malformed frames`() {
        assertNull(EnvelopeCodec.decode("not json"))
        assertNull(EnvelopeCodec.decode("[]"))
        assertNull(EnvelopeCodec.decode("""{"type":"join","id":"m-1","payload":{}}"""))
        assertNull(EnvelopeCodec.decode("""{"v":"0.1","id":"m-1","payload":{}}"""))
        assertNull(EnvelopeCodec.decode("""{"v":"0.1","type":"join","payload":{}}"""))
        assertNull(EnvelopeCodec.decode("""{"v":"0.1","type":"join","id":"bad id!","payload":{}}"""))
        assertNull(EnvelopeCodec.decode("""{"v":"0.1","type":"join","id":"m-1","payload":[]}"""))
        assertNull(EnvelopeCodec.decode("""{"v":"0.1","type":"join","id":"m-1","payload":{},"ts":-5}"""))
    }

    @Test
    fun `decode parses server from and replyTo`() {
        val raw = """
            {"v":"0.1","type":"create-offer","id":"s-120","replyTo":"m-020",
             "from":{"peerId":"p_31ab0c42","role":"sender","device":{"name":"Pixel 8","platform":"android"}},
             "payload":{}}
        """.trimIndent()
        val envelope = EnvelopeCodec.decode(raw)
        assertNotNull(envelope)
        assertEquals("m-020", envelope!!.replyTo)
        assertEquals("p_31ab0c42", envelope.from?.peerId)
        assertEquals("sender", envelope.from?.role)
        assertEquals("Pixel 8", envelope.from?.device?.name)
    }

    @Test
    fun `version policy accepts only major zero`() {
        assertTrue(Protocol.isSupportedVersion("0.1"))
        assertTrue(Protocol.isSupportedVersion("0.2"))
        assertTrue(Protocol.isSupportedVersion("0.99"))
        assertTrue(!Protocol.isSupportedVersion("1.0"))
        assertTrue(!Protocol.isSupportedVersion("0"))
        assertTrue(!Protocol.isSupportedVersion("0.x"))
        assertTrue(!Protocol.isSupportedVersion(""))
    }

    @Test
    fun `websocket url is derived from host and port`() {
        assertEquals("ws://192.168.1.42:8787/ws", Protocol.websocketUrl("192.168.1.42"))
        assertEquals("ws://10.0.0.5:9000/ws", Protocol.websocketUrl("10.0.0.5", 9000))
        assertEquals("ws://[fe80::1]:8787/ws", Protocol.websocketUrl("fe80::1"))
        assertEquals("ws://[fe80::1]:8787/ws", Protocol.websocketUrl("[fe80::1]"))
    }
}
