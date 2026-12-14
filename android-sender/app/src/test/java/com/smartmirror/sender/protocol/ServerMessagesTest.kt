package com.smartmirror.sender.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerMessagesTest {

    @Test
    fun `sender welcome lists rooms and has no secrets`() {
        val payload = JSONObject(
            """
            {
              "peerId": "p_31ab0c42",
              "roomId": null,
              "rooms": [
                {"roomId":"A7K2","name":"Living Room TV","platform":"fireos","busy":false,"pairing":["qr","pin"]},
                {"roomId":"B8M3","name":"Bedroom","platform":"android","busy":true,"pairing":["pin"]},
                {"bad":"entry"}
              ],
              "expiresIn": 300,
              "server": {"name":"SmartMirror","version":"0.1.0"}
            }
            """.trimIndent(),
        )

        val welcome = ServerMessages.welcome(payload)
        assertEquals("p_31ab0c42", welcome.peerId)
        assertNull(welcome.roomId)
        assertNull(welcome.pin)
        assertNull(welcome.code)
        assertNull(welcome.qr)
        assertEquals(2, welcome.rooms.size)
        assertEquals("A7K2", welcome.rooms[0].roomId)
        assertEquals("Living Room TV", welcome.rooms[0].name)
        assertFalse(welcome.rooms[0].busy)
        assertTrue(welcome.rooms[0].supportsPin)
        assertTrue(welcome.rooms[0].supportsQr)
        assertTrue(welcome.rooms[1].busy)
        assertEquals(300, welcome.expiresIn)
        assertEquals("SmartMirror", welcome.serverName)
        assertEquals("0.1.0", welcome.serverVersion)
    }

    @Test
    fun `receiver welcome carries secrets and no rooms`() {
        val payload = JSONObject(
            """
            {
              "peerId": "p_9f2c1a77",
              "roomId": "A7K2",
              "pin": "4821",
              "code": "9F3KQ2",
              "qr": "smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2",
              "expiresIn": 300
            }
            """.trimIndent(),
        )
        val welcome = ServerMessages.welcome(payload)
        assertEquals("A7K2", welcome.roomId)
        assertEquals("4821", welcome.pin)
        assertEquals("9F3KQ2", welcome.code)
        assertTrue(welcome.rooms.isEmpty())
    }

    @Test
    fun `pair-result success exposes session peer and deadline`() {
        val payload = JSONObject(
            """
            {
              "ok": true,
              "sessionId": "s_77c1e0aa",
              "roomId": "A7K2",
              "peer": {"peerId":"p_9f2c1a77","role":"receiver","device":{"name":"Living Room TV","platform":"fireos"}},
              "offerDeadlineMs": 30000
            }
            """.trimIndent(),
        )
        val result = ServerMessages.pairResult(payload)
        assertTrue(result.ok)
        assertEquals("s_77c1e0aa", result.sessionId)
        assertEquals("A7K2", result.roomId)
        assertEquals("Living Room TV", result.peer?.device?.name)
        assertEquals("receiver", result.peer?.role)
        assertEquals(30000L, result.offerDeadlineMs)
        assertNull(result.attemptsRemaining)
    }

    @Test
    fun `pair-result failure exposes attempts and retry delay`() {
        val payload = JSONObject(
            """
            {"ok":false,"reason":"BAD_PIN","attemptsRemaining":3,"retryAfterMs":0}
            """.trimIndent(),
        )
        val result = ServerMessages.pairResult(payload)
        assertFalse(result.ok)
        assertEquals("BAD_PIN", result.reason)
        assertEquals(3, result.attemptsRemaining)
        assertEquals(0L, result.retryAfterMs)
    }

    @Test
    fun `error parses code retryable and known details`() {
        val payload = JSONObject(
            """
            {"code":"PIN_LOCKED","message":"Too many pairing attempts","retryable":true,
             "details":{"attemptsRemaining":0,"retryAfterMs":60000}}
            """.trimIndent(),
        )
        val error = ServerMessages.error(payload)
        assertEquals("PIN_LOCKED", error.code)
        assertTrue(error.retryable)
        assertEquals(0, error.attemptsRemaining)
        assertEquals(60000L, error.retryAfterMs)
    }

    @Test
    fun `error tolerates missing details and message`() {
        val error = ServerMessages.error(JSONObject("""{"code":"BAD_MESSAGE"}"""))
        assertEquals("BAD_MESSAGE", error.code)
        assertNull(error.message)
        assertFalse(error.retryable)
        assertNull(error.retryAfterMs)
    }

    @Test
    fun `peer-left defaults to disconnect`() {
        val info = ServerMessages.peerLeft(JSONObject("""{"sessionId":"s_1"}"""))
        assertEquals("disconnect", info.reason)
        assertEquals("s_1", info.sessionId)
    }

    @Test
    fun `answer sdp is extracted only for the answer type`() {
        val valid = JSONObject("""{"sdp":{"type":"answer","sdp":"v=0\r\n"}}""")
        assertEquals("v=0\r\n", ServerMessages.answerSdp(valid))

        val wrongType = JSONObject("""{"sdp":{"type":"offer","sdp":"v=0"}}""")
        assertNull(ServerMessages.answerSdp(wrongType))

        assertNull(ServerMessages.answerSdp(JSONObject("{}")))
    }

    @Test
    fun `remote ice distinguishes candidates from end-of-candidates`() {
        val end = ServerMessages.remoteIce(JSONObject("""{"candidate":null}"""))
        assertTrue(end is RemoteIce.EndOfCandidates)

        val candidate = ServerMessages.remoteIce(
            JSONObject(
                """
                {"candidate":{"candidate":"candidate:1 1 udp 1 192.168.1.42 54321 typ host",
                 "sdpMid":"0","sdpMLineIndex":0,"usernameFragment":"4a1b"}}
                """.trimIndent(),
            ),
        )
        assertTrue(candidate is RemoteIce.Candidate)
        val payload = (candidate as RemoteIce.Candidate).payload
        assertEquals("0", payload.sdpMid)
        assertEquals(0, payload.sdpMLineIndex)
        assertEquals("4a1b", payload.usernameFragment)

        assertNull(ServerMessages.remoteIce(JSONObject("{}")))
    }
}
