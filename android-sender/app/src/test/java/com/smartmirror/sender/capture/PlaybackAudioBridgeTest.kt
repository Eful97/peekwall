package com.smartmirror.sender.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Availability is a pure decision (no Android runtime needed) and the adapter must
 * forward PCM into WebRTC's requested layout — or silence when the bridge is off.
 */
class PlaybackAudioBridgeTest {

    private fun pcm(buffer: ByteBuffer, shorts: Int): List<Int> {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        buffer.rewind()
        return List(shorts) { buffer.short.toInt() }
    }

    // --- availability -------------------------------------------------------

    @Test
    fun `availability is granted on Android 10 with record audio`() {
        assertEquals(
            PlaybackAudioAvailability.AVAILABLE,
            PlaybackAudioBridges.availability(sdkInt = 29, recordAudioGranted = true),
        )
    }

    @Test
    fun `availability reports unsupported os before Android 10`() {
        assertEquals(
            PlaybackAudioAvailability.UNSUPPORTED_OS,
            PlaybackAudioBridges.availability(sdkInt = 28, recordAudioGranted = true),
        )
    }

    @Test
    fun `availability reports the missing record audio permission`() {
        assertEquals(
            PlaybackAudioAvailability.PERMISSION_DENIED,
            PlaybackAudioBridges.availability(sdkInt = 34, recordAudioGranted = false),
        )
    }

    @Test
    fun `bridge is unavailable when capture is not permitted`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = false)
        assertFalse(bridge.isAvailable)
    }

    @Test
    fun `bridge is available when capture is permitted`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = true)
        assertTrue(bridge.isAvailable)
        assertEquals(48_000, bridge.sampleRate)
        assertEquals(2, bridge.channelCount)
    }

    // --- PCM path -----------------------------------------------------------

    @Test
    fun `bridge forwards captured stereo pcm to the adm buffer`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = true)
        bridge.onCaptureSamples(shortArrayOf(1_000, -1_000, 2_000, -2_000), 4)

        val out = ByteBuffer.allocate(4 * 2)
        assertEquals(8, bridge.renderPlaybackPcm(out, 8, 2, 48_000))

        assertEquals(listOf(1_000, -1_000, 2_000, -2_000), pcm(out, 4))
    }

    @Test
    fun `bridge converts stereo to mono for a mono adm request`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = true)
        bridge.onCaptureSamples(shortArrayOf(1_000, 3_000), 2)

        val out = ByteBuffer.allocate(2)
        bridge.renderPlaybackPcm(out, 2, 1, 48_000)

        assertEquals(listOf(2_000), pcm(out, 1))
    }

    @Test
    fun `bridge resamples when the adm asks for a different rate`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = true)
        val samples = ShortArray(480 * 2) { 1_000 }
        bridge.onCaptureSamples(samples, samples.size)

        val out = ByteBuffer.allocate(240 * 2 * 2)
        bridge.renderPlaybackPcm(out, out.capacity(), 2, 24_000)

        // Downsample by two: every emitted sample must be the (constant) source value.
        for (value in pcm(out, 240 * 2)) assertEquals(1_000, value)
    }

    @Test
    fun `unavailable bridge never forwards pcm`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = false)
        bridge.onCaptureSamples(shortArrayOf(1_000, 1_000), 2)

        val out = ByteBuffer.allocate(4)
        bridge.renderPlaybackPcm(out, 4, 2, 48_000)

        for (value in pcm(out, 2)) assertEquals(0, value)
    }

    @Test
    fun `reset empties the bridge queue`() {
        val bridge = PlaybackAudioBridgeImpl(isAvailable = true)
        bridge.onCaptureSamples(shortArrayOf(9, 9), 2)
        bridge.reset()

        val out = ByteBuffer.allocate(4)
        bridge.renderPlaybackPcm(out, 4, 2, 48_000)

        for (value in pcm(out, 2)) assertEquals(0, value)
        assertEquals(0L, bridge.bufferedFrames())
    }
}
