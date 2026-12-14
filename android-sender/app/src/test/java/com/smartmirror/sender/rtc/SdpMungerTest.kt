package com.smartmirror.sender.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpMungerTest {

    private val offer = """
        v=0
        o=- 4611731400430051336 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        a=group:BUNDLE 0 1
        a=msid-semantic: WMS
        m=video 9 UDP/TLS/RTP/SAVPF 96 97 98 99
        c=IN IP4 0.0.0.0
        a=rtcp:9 IN IP4 0.0.0.0
        a=ice-ufrag:abcd
        a=ice-pwd:abcdefghijklmnopqrstuvwx
        a=fingerprint:sha-256 AA:BB:CC
        a=setup:actpass
        a=mid:0
        a=sendrecv
        a=rtcp-mux
        a=rtpmap:96 VP8/90000
        a=rtcp-fb:96 goog-remb
        a=rtpmap:97 H264/90000
        a=fmtp:97 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f
        a=rtcp-fb:97 nack
        a=rtcp-fb:97 nack pli
        a=rtpmap:98 rtx/90000
        a=fmtp:98 apt=97
        a=rtpmap:99 VP9/90000
        a=ssrc:111 cname:test
        a=ssrc:111 msid:stream track
        m=audio 9 UDP/TLS/RTP/SAVPF 111
        c=IN IP4 0.0.0.0
        a=mid:1
        a=sendrecv
        a=rtcp-mux
        a=rtpmap:111 opus/48000/2
        a=fmtp:111 minptime=10;useinbandfec=1
    """.trimIndent()

    private fun munge(sdp: String = offer, profile: VideoProfile = VideoProfile()) =
        SdpMunger.forceH264ConstrainedBaseline(sdp, profile)

    @Test
    fun `reduces the video m-line to the H264 payload type`() {
        val munged = munge()
        val videoLine = munged.replace("\r\n", "\n").lines().first { it.startsWith("m=video ") }
        assertEquals("m=video 9 UDP/TLS/RTP/SAVPF 97", videoLine)
    }

    @Test
    fun `sets send-side bandwidth in kbps and bps`() {
        val munged = munge()
        assertTrue(munged.contains("b=AS:2500\r\n"))
        assertTrue(munged.contains("b=TIAS:2500000\r\n"))

        val lines = munged.replace("\r\n", "\n").lines()
        val videoIndex = lines.indexOfFirst { it.startsWith("m=video ") }
        assertEquals("b=AS:2500", lines[videoIndex + 1])
        assertEquals("b=TIAS:2500000", lines[videoIndex + 2])
    }

    @Test
    fun `writes constrained baseline packetization-mode 1 and level caps`() {
        val munged = munge()
        val fmtp = munged.replace("\r\n", "\n").lines().first { it.startsWith("a=fmtp:97 ") }
        assertTrue(fmtp.contains("profile-level-id=42e028"))
        assertTrue(fmtp.contains("packetization-mode=1"))
        assertTrue(fmtp.contains("level-asymmetry-allowed=1"))
        assertTrue(fmtp.contains("max-fs=3600")) // 1280*720/256
        assertTrue(fmtp.contains("max-mbps=108000")) // max-fs * 30
        assertTrue(fmtp.contains("max-fr=30"))
        assertEquals(1, munged.replace("\r\n", "\n").lines().count { it.startsWith("a=fmtp:97 ") })
    }

    @Test
    fun `removes VP8 VP9 and rtx codec lines`() {
        val munged = munge()
        assertFalse(munged.contains("VP8"))
        assertFalse(munged.contains("VP9"))
        assertFalse(munged.contains("rtx/90000"))
        assertFalse(munged.contains("apt=97"))
        assertFalse(munged.contains("rtpmap:96"))
        assertFalse(munged.contains("rtpmap:99"))

        val videoSection = munged.substringBefore("m=audio")
        assertTrue(videoSection.contains("a=rtpmap:97 H264/90000"))
    }

    @Test
    fun `adds nack and pli feedback for the H264 payload type`() {
        val munged = munge()
        assertEquals(1, munged.replace("\r\n", "\n").lines().count { it == "a=rtcp-fb:97 nack" })
        assertEquals(1, munged.replace("\r\n", "\n").lines().count { it == "a=rtcp-fb:97 nack pli" })
    }

    @Test
    fun `leaves the audio section untouched`() {
        val munged = munge()
        assertTrue(munged.contains("m=audio 9 UDP/TLS/RTP/SAVPF 111"))
        assertTrue(munged.contains("a=rtpmap:111 opus/48000/2"))
        assertTrue(munged.contains("a=fmtp:111 minptime=10;useinbandfec=1"))
        // Only the video m-line gets bandwidth lines.
        assertEquals(1, munged.replace("\r\n", "\n").lines().count { it.startsWith("b=AS:") })
    }

    @Test
    fun `keeps ice dtls and bundle attributes`() {
        val munged = munge()
        assertTrue(munged.contains("a=ice-ufrag:abcd"))
        assertTrue(munged.contains("a=ice-pwd:abcdefghijklmnopqrstuvwx"))
        assertTrue(munged.contains("a=fingerprint:sha-256 AA:BB:CC"))
        assertTrue(munged.contains("a=setup:actpass"))
        assertTrue(munged.contains("a=group:BUNDLE 0 1"))
        assertTrue(munged.contains("a=mid:0"))
        assertTrue(munged.contains("a=ssrc:111 cname:test"))
    }

    @Test
    fun `output uses CRLF framing and a trailing CRLF`() {
        val munged = munge()
        assertTrue(munged.startsWith("v=0\r\n"))
        assertTrue(munged.contains("\r\nm=video "))
        assertTrue(munged.endsWith("\r\n"))
        assertFalse(munged.contains("\n\n"))
    }

    @Test
    fun `is idempotent`() {
        val once = munge()
        val twice = munge(once)
        assertEquals(once, twice)
    }

    @Test
    fun `returns the input unchanged when no H264 is offered`() {
        val vp8Only = """
            v=0
            s=-
            t=0 0
            m=video 9 UDP/TLS/RTP/SAVPF 96
            c=IN IP4 0.0.0.0
            a=mid:0
            a=rtpmap:96 VP8/90000
        """.trimIndent()
        assertEquals(vp8Only, munge(vp8Only))
    }

    @Test
    fun `returns the input unchanged without a video m-line`() {
        val audioOnly = "v=0\r\ns=-\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
        assertEquals(audioOnly, munge(audioOnly))
    }

    @Test
    fun `uses 1080p limits for the max profile`() {
        val munged = munge(profile = VideoProfile.from(1920, 1080, 30, 6000))
        val fmtp = munged.replace("\r\n", "\n").lines().first { it.startsWith("a=fmtp:97 ") }
        assertTrue(fmtp.contains("max-fs=8100")) // 1920*1080/256
        assertTrue(fmtp.contains("max-mbps=243000"))
        assertTrue(munged.contains("b=AS:6000"))
    }

    @Test
    fun `inserts codec parameters when rtpmap for H264 is missing`() {
        val minimal = """
            v=0
            s=-
            t=0 0
            m=video 9 UDP/TLS/RTP/SAVPF 97
            c=IN IP4 0.0.0.0
            a=mid:0
        """.trimIndent()
        val munged = munge(minimal)
        assertTrue(munged.contains("a=rtpmap:97 H264/90000"))
        assertTrue(munged.contains("profile-level-id=42e028"))
    }

    // --- audio preservation (the audio m-line carries the playback-capture Opus) ---

    private val multiCodecAudioOffer = """
        v=0
        o=- 1 2 IN IP4 127.0.0.1
        s=-
        t=0 0
        a=group:BUNDLE 0 1
        m=video 9 UDP/TLS/RTP/SAVPF 96 97
        c=IN IP4 0.0.0.0
        a=mid:0
        a=sendrecv
        a=rtcp-mux
        a=rtpmap:96 VP8/90000
        a=rtpmap:97 H264/90000
        a=fmtp:97 profile-level-id=42e028;packetization-mode=1
        m=audio 9 UDP/TLS/RTP/SAVPF 111 63
        c=IN IP4 0.0.0.0
        a=mid:1
        a=sendrecv
        a=rtcp-mux
        a=rtpmap:111 opus/48000/2
        a=fmtp:111 minptime=10;useinbandfec=1;stereo=1
        a=rtcp-fb:111 transport-cc
        a=rtpmap:63 red/48000/2
        a=fmtp:63 111/111
        a=ssrc:222 cname:audio
        a=ssrc:222 msid:stream audio-track
    """.trimIndent()

    @Test
    fun `preserves every audio codec when more than one is offered`() {
        val munged = munge(multiCodecAudioOffer)
        assertTrue(munged.contains("m=audio 9 UDP/TLS/RTP/SAVPF 111 63"))
        assertTrue(munged.contains("a=rtpmap:111 opus/48000/2"))
        assertTrue(munged.contains("a=fmtp:111 minptime=10;useinbandfec=1;stereo=1"))
        assertTrue(munged.contains("a=rtcp-fb:111 transport-cc"))
        assertTrue(munged.contains("a=rtpmap:63 red/48000/2"))
        assertTrue(munged.contains("a=fmtp:63 111/111"))
        assertTrue(munged.contains("a=ssrc:222 msid:stream audio-track"))
    }

    @Test
    fun `leaves the complete audio section byte-identical`() {
        val input = multiCodecAudioOffer.replace("\r\n", "\n").substringAfter("m=audio").trimEnd()
        val output = munge(multiCodecAudioOffer).replace("\r\n", "\n").substringAfter("m=audio").trimEnd()
        assertEquals(input, output)
    }

    @Test
    fun `never applies video bandwidth or fmtp lines to the audio section`() {
        val munged = munge(multiCodecAudioOffer)
        val audioSection = munged.replace("\r\n", "\n").substringAfter("m=audio")
        assertFalse(audioSection.contains("b=AS:"))
        assertFalse(audioSection.contains("b=TIAS:"))
        assertFalse(audioSection.contains("profile-level-id="))
        assertFalse(audioSection.contains("packetization-mode="))
        assertTrue(munged.contains("a=group:BUNDLE 0 1"))
    }
}
