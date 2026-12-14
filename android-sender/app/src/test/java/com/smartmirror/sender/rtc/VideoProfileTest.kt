package com.smartmirror.sender.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoProfileTest {

    @Test
    fun `defaults match the v0_1 media contract`() {
        val profile = VideoProfile()
        assertEquals(1280, profile.width)
        assertEquals(720, profile.height)
        assertEquals(30, profile.fps)
        assertEquals(2500, profile.maxBitrateKbps)
        assertEquals("1280x720@30 2500kbps", "${profile.width}x${profile.height}@${profile.fps} ${profile.maxBitrateKbps}kbps")
    }

    @Test
    fun `keeps 1080p30 at the ceiling`() {
        val profile = VideoProfile.from(1920, 1080, 30, 6000)
        assertEquals(1920, profile.width)
        assertEquals(1080, profile.height)
        assertEquals(30, profile.fps)
        assertEquals(6000, profile.maxBitrateKbps)
    }

    @Test
    fun `clamps resolution to 1920x1080`() {
        val profile = VideoProfile.from(2560, 1440, 30, 2500)
        assertEquals(1920, profile.width)
        assertEquals(1080, profile.height)
    }

    @Test
    fun `clamps tiny resolutions`() {
        val profile = VideoProfile.from(100, 100, 30, 2500)
        assertEquals(320, profile.width)
        assertEquals(240, profile.height)
    }

    @Test
    fun `rounds odd dimensions down to even pixels`() {
        val profile = VideoProfile.from(1279, 719, 30, 2500)
        assertEquals(1278, profile.width)
        assertEquals(718, profile.height)
    }

    @Test
    fun `clamps fps to 15-30`() {
        assertEquals(30, VideoProfile.from(1280, 720, 60, 2500).fps)
        assertEquals(15, VideoProfile.from(1280, 720, 5, 2500).fps)
        assertEquals(24, VideoProfile.from(1280, 720, 24, 2500).fps)
    }

    @Test
    fun `clamps bitrate to 1-6 Mbps`() {
        assertEquals(1000, VideoProfile.clampBitrate(500))
        assertEquals(1000, VideoProfile.clampBitrate(0))
        assertEquals(6000, VideoProfile.clampBitrate(9000))
        assertEquals(2500, VideoProfile.clampBitrate(2500))
    }

    @Test
    fun `keyframe interval is two seconds`() {
        assertEquals(60, VideoProfile.keyframeIntervalFrames(30))
        assertEquals(30, VideoProfile.keyframeIntervalFrames(15))
        assertEquals(60, VideoProfile.keyframeIntervalFrames(60)) // clamped fps
        assertEquals(2, VideoProfile.KEYFRAME_INTERVAL_SECONDS)
    }

    @Test
    fun `media description reflects the normalized profile`() {
        val media = VideoProfile.from(2560, 1440, 60, 9000).toMediaDescription(audio = true)
        assertTrue(media.video)
        assertTrue(media.audio)
        assertEquals(1920, media.width)
        assertEquals(1080, media.height)
        assertEquals(30, media.fps)
        assertEquals(6000, media.maxBitrateKbps)
    }

    @Test
    fun `audio flag is propagated`() {
        val withAudio = VideoProfile().toMediaDescription(audio = true)
        val withoutAudio = VideoProfile().toMediaDescription(audio = false)
        assertTrue(withAudio.audio)
        assertFalse(withoutAudio.audio)
    }
}
