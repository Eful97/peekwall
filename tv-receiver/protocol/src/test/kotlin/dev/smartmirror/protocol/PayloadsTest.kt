package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Payload shapes from docs/SIGNALING_PROTOCOL.md §6, exercised as the receiver sees them. */
class PayloadsTest {

    private fun envelope(raw: String): Envelope =
        (Envelope.parse(raw) as EnvelopeParseResult.Success).envelope

    @Test
    fun `parses the documented receiver welcome`() {
        val welcome = Payloads.welcome(
            envelope(
                """
                {"v":"0.1","type":"welcome","id":"s-101","replyTo":"m-001","payload":{
                 "peerId":"p_9f2c1a77","roomId":"A7K2","pin":"4821","code":"9F3KQ2",
                 "qr":"smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2&name=Living%20Room%20TV",
                 "expiresIn":300,"server":{"name":"SmartMirror","version":"0.1.0"}}}
                """.trimIndent(),
            ),
        )
        assertEquals("p_9f2c1a77", welcome.peerId)
        assertEquals("A7K2", welcome.roomId)
        assertEquals("4821", welcome.pin)
        assertEquals("9F3KQ2", welcome.code)
        assertEquals(300L, welcome.expiresIn)
        assertNotNull(welcome.qr)
        assertEquals("Living Room TV", (QrUri.parse(welcome.qr) as QrParseResult.Ok).target.name)
    }

    @Test
    fun `parses a sender welcome with room list`() {
        val welcome = Payloads.welcome(
            envelope(
                """
                {"v":"0.1","type":"welcome","id":"s-102","payload":{"peerId":"p_31ab0c42","roomId":null,
                 "rooms":[{"roomId":"A7K2","name":"Living Room TV","platform":"fireos","busy":false,
                 "pairing":["qr","pin"]}]}}
                """.trimIndent(),
            ),
        )
        assertNull(welcome.roomId)
        assertEquals(1, welcome.rooms.size)
        assertEquals("A7K2", welcome.rooms[0].roomId)
        assertEquals(Platform.FIRE_OS, welcome.rooms[0].platform)
        assertEquals(listOf("qr", "pin"), welcome.rooms[0].pairing)
    }

    @Test
    fun `parses pair-result success with peer`() {
        val result = Payloads.pairResult(
            envelope(
                """
                {"v":"0.1","type":"pair-result","id":"s-110","payload":{"ok":true,
                 "sessionId":"s_77c1e0aa","roomId":"A7K2","peer":{"peerId":"p_31ab0c42",
                 "role":"sender","device":{"name":"Pixel 8","platform":"android"}},
                 "offerDeadlineMs":30000}}
                """.trimIndent(),
            ),
        )
        assertTrue(result.ok)
        assertEquals("s_77c1e0aa", result.sessionId)
        assertEquals("A7K2", result.roomId)
        assertEquals(Role.SENDER, result.peer?.role)
        assertEquals("Pixel 8", result.peer?.device?.name)
    }

    @Test
    fun `parses pair-result failure with retry hints`() {
        val result = Payloads.pairResult(
            envelope(
                """{"v":"0.1","type":"pair-result","id":"s-111","payload":{"ok":false,
                   "reason":"BAD_PIN","attemptsRemaining":3,"retryAfterMs":0}}""",
            ),
        )
        assertFalse(result.ok)
        assertEquals("BAD_PIN", result.reason)
        assertEquals(3, result.attemptsRemaining)
        assertEquals(0L, result.retryAfterMs)
    }

    @Test
    fun `parses qr-payload with rotation fields`() {
        val payload = Payloads.qrPayload(
            envelope(
                """{"v":"0.1","type":"qr-payload","id":"s-130","payload":{
                   "uri":"smartmirror://pair?v=0.1&ip=192.168.1.42&port=8787&room=A7K2&code=9F3KQ2",
                   "roomId":"A7K2","code":"9F3KQ2","pin":"4821","expiresAt":1762754700000}}""",
            ),
        )
        assertEquals("9F3KQ2", payload.code)
        assertEquals("4821", payload.pin)
        assertEquals(1762754700000L, payload.expiresAt)
    }

    @Test
    fun `parses create-offer with media hints and sender ref`() {
        val offer = Payloads.offer(
            envelope(
                """
                {"v":"0.1","type":"create-offer","id":"s-120","from":{"peerId":"p_31ab0c42","role":"sender",
                 "device":{"name":"Pixel 8","platform":"android"}},"payload":{
                 "sdp":{"type":"offer","sdp":"v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"},
                 "media":{"video":true,"audio":true,"width":1280,"height":720,"fps":30,"maxBitrateKbps":2500}}}
                """.trimIndent(),
            ),
        )
        assertTrue(offer.sdp.startsWith("v=0"))
        assertEquals("Pixel 8", offer.peer?.device?.name)
        assertEquals(1280, offer.width)
        assertEquals(720, offer.height)
        assertEquals(30, offer.fps)
        assertEquals(2500, offer.maxBitrateKbps)
        assertEquals("1280x720 30fps audio", offer.mediaSummary)
    }

    @Test
    fun `rejects a create-offer whose sdp type is not offer`() {
        val bad = envelope(
            """{"v":"0.1","type":"create-offer","id":"s-120","payload":{"sdp":{"type":"answer","sdp":"v=0"}}}""",
        )
        org.junit.jupiter.api.assertThrows<ProtocolException> { Payloads.offer(bad) }
    }

    @Test
    fun `parses ice candidate and end-of-candidates`() {
        val candidate = Payloads.ice(
            envelope(
                """{"v":"0.1","type":"ice","id":"m-040","payload":{"candidate":{
                   "candidate":"candidate:842163049 1 udp 1677729535 192.168.1.42 54321 typ host generation 0",
                   "sdpMid":"0","sdpMLineIndex":0,"usernameFragment":"4a1b"}}}""",
            ),
        )
        assertTrue(candidate is IcePayload.Candidate)
        assertEquals(0, (candidate as IcePayload.Candidate).sdpMLineIndex)
        assertEquals("0", candidate.sdpMid)
        assertEquals("4a1b", candidate.usernameFragment)

        val end = Payloads.ice(
            envelope("""{"v":"0.1","type":"ice","id":"m-041","payload":{"candidate":null}}"""),
        )
        assertEquals(IcePayload.EndOfCandidates, end)
    }

    @Test
    fun `rejects ice without a candidate key`() {
        val bad = envelope("""{"v":"0.1","type":"ice","id":"m-041","payload":{}}""")
        org.junit.jupiter.api.assertThrows<ProtocolException> { Payloads.ice(bad) }
    }

    @Test
    fun `parses peer-left reasons including unknown ones`() {
        val bye = Payloads.peerLeft(
            envelope("""{"v":"0.1","type":"peer-left","id":"s-141","payload":{"sessionId":"s_77c1e0aa","reason":"bye"}}"""),
        )
        assertEquals(PeerLeftReason.BYE, bye.reason)

        val unknown = Payloads.peerLeft(
            envelope("""{"v":"0.1","type":"peer-left","id":"s-142","payload":{"reason":"future-reason"}}"""),
        )
        assertNull(unknown.reason)
        assertEquals("future-reason", unknown.rawReason)
    }

    @Test
    fun `joins with the receiver role and flavor platform`() {
        val device = Device(
            name = "Living Room TV",
            platform = Platform.FIRE_OS,
            appVersion = "0.1.0",
            model = "AFTKA",
        )
        val envelope = Payloads.join(Role.RECEIVER, device, listOf("h264", "vp8", "opus", "audio"), id = "m-001")
        val json = envelope.toJsonString()
        assertTrue(json.contains("\"role\":\"receiver\""))
        assertTrue(json.contains("\"platform\":\"fireos\""))
        assertTrue(json.contains("\"capabilities\":[\"h264\",\"vp8\",\"opus\",\"audio\"]"))
        val parsed = Json.parse(json) as JsonValue.Obj
        assertEquals("receiver", parsed.obj("payload")?.string("role"))
        assertEquals("0.1", parsed.string("v"))
    }

    @Test
    fun `builds qr request and rotate envelopes`() {
        val request = Payloads.qr(QrAction.REQUEST, id = "m-050")
        assertEquals("qr", request.type)
        assertEquals("m-050", request.id)
        assertEquals("request", request.payload.string("action"))

        val rotate = Payloads.qr(QrAction.ROTATE, id = "m-051")
        assertEquals("rotate", rotate.payload.string("action"))
    }

    @Test
    fun `builds an answer envelope with the right sdp shape`() {
        val envelope = Payloads.answer("v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n", id = "m-030")
        val sdp = assertNotNull(envelope.payload.obj("sdp"))
        assertEquals("answer", sdp.string("type"))
        assertEquals("v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n", sdp.string("sdp"))
        assertEquals("answer", envelope.type)
        assertEquals("0.1", envelope.v)
    }

    @Test
    fun `builds ice candidate and end-of-candidates envelopes`() {
        val candidate = Payloads.ice(IceCandidate("candidate:1 1 udp 1 10.0.0.2 5000 typ host", "0", 0, "abcd"), id = "m-040")
        val obj = assertNotNull(candidate.payload.obj("candidate"))
        assertEquals("0", obj.string("sdpMid"))
        assertEquals(0L, obj.integral("sdpMLineIndex"))

        val end = Payloads.ice(null, id = "m-041")
        assertEquals(JsonValue.Null, end.payload["candidate"])
    }

    @Test
    fun `builds pong echoing t verbatim`() {
        val pong = Payloads.pong(1762754460000L, id = "m-071")
        assertEquals("pong", pong.type)
        assertEquals(1762754460000L, pong.payload.integral("t"))
        assertEquals(JsonValue.Obj(emptyMap()), Payloads.pong(null).payload)
    }

    @Test
    fun `builds bye and leave envelopes`() {
        val bye = Payloads.bye("user-stopped", id = "m-060")
        assertEquals("bye", bye.type)
        assertEquals("user-stopped", bye.payload.string("reason"))
        val leave = Payloads.leave(id = "m-061")
        assertEquals("leave", leave.type)
        assertEquals(emptyMap<String, JsonValue>(), leave.payload.fields)
    }

    @Test
    fun `parses a server error`() {
        val error = Payloads.serverError(
            envelope(
                """{"v":"0.1","type":"error","id":"s-150","payload":{"code":"PIN_LOCKED",
                   "message":"Too many pairing attempts","retryable":true,
                   "details":{"retryAfterMs":60000}}}""",
            ),
        )
        assertEquals(ErrorCode.PIN_LOCKED, error.code)
        assertTrue(error.retryable)
        assertEquals(60000L, error.details?.integral("retryAfterMs"))
    }

    @Test
    fun `unknown error codes are preserved as raw strings`() {
        val error = Payloads.serverError(
            envelope("""{"v":"0.1","type":"error","id":"s-151","payload":{"code":"FUTURE_CODE"}}"""),
        )
        assertNull(error.code)
        assertEquals("FUTURE_CODE", error.rawCode)
    }
}
