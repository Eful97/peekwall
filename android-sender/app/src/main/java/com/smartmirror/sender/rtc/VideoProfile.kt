package com.smartmirror.sender.rtc

import com.smartmirror.sender.protocol.MediaDescription

/**
 * Capture profile from `docs/ARCHITECTURE.md` §2.
 *
 * Default 1280×720@30 with 2.5 Mbps; hard ceiling 1920×1080@30; bitrate adaptive
 * within 1.0–6.0 Mbps; keyframe interval 2 s.
 */
data class VideoProfile(
    val width: Int = DEFAULT_WIDTH,
    val height: Int = DEFAULT_HEIGHT,
    val fps: Int = DEFAULT_FPS,
    val maxBitrateKbps: Int = DEFAULT_MAX_BITRATE_KBPS,
    /** Under pressure keep the frame rate and lower the resolution (video, games). */
    val preferMotion: Boolean = false,
) {
    /** Dimensions rounded down to even pixels (H.264 macroblock alignment). */
    fun normalized(): VideoProfile =
        from(width, height, fps, maxBitrateKbps).copy(preferMotion = preferMotion)

    fun keyframeIntervalFrames(): Int = keyframeIntervalFrames(fps)

    fun toMediaDescription(audio: Boolean): MediaDescription {
        val safe = normalized()
        return MediaDescription(
            video = true,
            audio = audio,
            width = safe.width,
            height = safe.height,
            fps = safe.fps,
            maxBitrateKbps = safe.maxBitrateKbps,
        )
    }

    companion object {
        /** Above the protocol's 720p default: photos and text need the pixels. */
        val SHARP get() = VideoProfile(MAX_WIDTH, MAX_HEIGHT, maxBitrateKbps = MAX_BITRATE_KBPS)
        val SMOOTH get() = VideoProfile(maxBitrateKbps = 4000, preferMotion = true)

        const val DEFAULT_WIDTH = 1280
        const val DEFAULT_HEIGHT = 720
        const val DEFAULT_FPS = 30
        const val DEFAULT_MAX_BITRATE_KBPS = 2500

        const val MAX_WIDTH = 1920
        const val MAX_HEIGHT = 1080
        const val MIN_WIDTH = 320
        const val MIN_HEIGHT = 240

        const val MIN_FPS = 15
        const val MAX_FPS = 30

        const val MIN_BITRATE_KBPS = 1000
        const val MAX_BITRATE_KBPS = 6000

        const val KEYFRAME_INTERVAL_SECONDS = 2

        fun clampBitrate(kbps: Int): Int =
            kbps.coerceIn(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS)

        fun keyframeIntervalFrames(fps: Int): Int =
            fps.coerceIn(MIN_FPS, MAX_FPS) * KEYFRAME_INTERVAL_SECONDS

        /** Clamp + align an arbitrary request to what the pipeline can actually encode. */
        fun from(width: Int, height: Int, fps: Int, maxBitrateKbps: Int): VideoProfile =
            VideoProfile(
                width = width.coerceIn(MIN_WIDTH, MAX_WIDTH).let { it - (it % 2) },
                height = height.coerceIn(MIN_HEIGHT, MAX_HEIGHT).let { it - (it % 2) },
                fps = fps.coerceIn(MIN_FPS, MAX_FPS),
                maxBitrateKbps = clampBitrate(maxBitrateKbps),
            )
    }
}
