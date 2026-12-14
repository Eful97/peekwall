package com.smartmirror.sender.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientMessagesTest {

    private val device = DeviceInfo(
        name = "Pixel 8",
        platform = "android",
        appVersion = "0.1.0",
        model = "shiba",
    )

    @Test
    fun `join advertises the sender role and capabilities`() {
        val payload = ClientMessages.join(device)
        assertEquals("sender", payload.getString("role"))
        assertEquals("Pixel 8", payload.getJSONObject("device").getString("name"))
        assertEquals("android", payload.getJSONObject("device").getString("platform"))
        assertEquals("0.1.0", payload.getJSONObject("device").getString("appVersion"))
        assertEquals("shiba", payload.getJSONObject("device").getString("model"))

        val capabilities = payload.getJSONArray("capabilities")
        assertEquals(listOf("h264", "opus", "audio"), (0 until capabilities.length()).map { capabilities.getString(it) })
    }

    @Test
    fun `join omits model when unknown`() {
        val payload = ClientMessages.join(DeviceInfo("Phone", "android", "0.1.0"))
        assertFalse(payload.getJSONObject("device").has("model"))
    }

    @Test
    fun `pair-pin uses the pin method`() {
        val payload = ClientMessages.pairPin("A7K2", "4821")
        assertEquals("pin", payload.getString("method"))
        assertEquals("A7K2", payload.getString("roomId"))
        assertEquals("4821", payload.getString("pin"))
        assertFalse(payload.has("code"))
    }

    @Test
    fun `pair-pin uses the qr method`() {
        val payload = ClientMessages.pairQr("A7K2", "9F3KQ2")
        assertEquals("qr", payload.getString("method"))
        assertEquals("A7K2", payload.getString("roomId"))
        assertEquals("9F3KQ2", payload.getString("code"))
        assertFalse(payload.has("pin"))
    }

    @Test
    fun `create-offer carries sdp and advisory media`() {
        val payload = ClientMessages.createOffer("v=0\r\n", MediaDescription(audio = true))
        val sdp = payload.getJSONObject("sdp")
        assertEquals("offer", sdp.getString("type"))
        assertEquals("v=0\r\n", sdp.getString("sdp"))

        val media = payload.getJSONObject("media")
        assertTrue(media.getBoolean("video"))
        assertTrue(media.getBoolean("audio"))
        assertEquals(1280, media.getInt("width"))
        assertEquals(720, media.getInt("height"))
        assertEquals(30, media.getInt("fps"))
        assertEquals(2500, media.getInt("maxBitrateKbps"))
    }

    @Test
    fun `create-offer reports audio false when no audio track exists`() {
        val payload = ClientMessages.createOffer("v=0\r\n", MediaDescription(audio = false))
        assertFalse(payload.getJSONObject("media").getBoolean("audio"))
    }

    @Test
    fun `answer uses the answer sdp type`() {
        val payload = ClientMessages.answer("v=0\r\nanswer")
        assertEquals("answer", payload.getJSONObject("sdp").getString("type"))
        assertEquals("v=0\r\nanswer", payload.getJSONObject("sdp").getString("sdp"))
    }

    @Test
    fun `ice carries a candidate object`() {
        val payload = ClientMessages.ice(
            IcePayload(
                candidate = "candidate:1 1 udp 1677729535 192.168.1.42 54321 typ host",
                sdpMid = "0",
                sdpMLineIndex = 0,
            ),
        )
        val candidate = payload.getJSONObject("candidate")
        assertTrue(candidate.getString("candidate").startsWith("candidate:1"))
        assertEquals("0", candidate.getString("sdpMid"))
        assertEquals(0, candidate.getInt("sdpMLineIndex"))
    }

    @Test
    fun `ice null ends gathering`() {
        val payload = ClientMessages.ice(null)
        assertTrue(payload.has("candidate"))
        assertTrue(payload.isNull("candidate"))
    }

    @Test
    fun `ice omits unset optional fields`() {
        val payload = ClientMessages.ice(IcePayload("candidate:2 1 udp 1 10.0.0.2 1 typ host"))
        val candidate = payload.getJSONObject("candidate")
        assertFalse(candidate.has("sdpMid"))
        assertFalse(candidate.has("sdpMLineIndex"))
    }

    @Test
    fun `bye defaults to user-stopped`() {
        assertEquals("user-stopped", ClientMessages.bye().getString("reason"))
        assertEquals("capture-revoked", ClientMessages.bye(ByeReasons.CAPTURE_REVOKED).getString("reason"))
    }

    @Test
    fun `leave has an empty payload`() {
        assertEquals(0, ClientMessages.leave().length())
    }

    @Test
    fun `ping and pong echo t`() {
        assertEquals(1762754460000L, ClientMessages.ping(1762754460000L).getLong("t"))
        assertEquals(1762754460000L, ClientMessages.pong(1762754460000L).getLong("t"))
    }

    @Test
    fun `payloads are json objects that survive a round trip`() {
        val payload = ClientMessages.pairQr("A7K2", "9F3KQ2")
        val parsed = JSONObject(payload.toString())
        assertEquals(payload.getString("code"), parsed.getString("code"))
        assertNull(parsed.optString("pin").ifEmpty { null })
    }
}
