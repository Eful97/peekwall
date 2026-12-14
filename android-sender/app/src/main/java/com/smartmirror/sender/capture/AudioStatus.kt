package com.smartmirror.sender.capture

/**
 * Audio state surfaced to the UI.
 *
 * `docs/ARCHITECTURE.md` §2 is explicit that AudioPlaybackCapture only sees apps that
 * allow playback capture (most DRM video apps do not). The sender must say so instead of
 * looking broken, hence a first-class status rather than a boolean.
 */
enum class AudioStatus {
    UNKNOWN,
    AVAILABLE,
    UNAVAILABLE_DRM,
    UNAVAILABLE_PERMISSION,
    UNAVAILABLE_BRIDGE,
    UNSUPPORTED_OS;

    val isUsable: Boolean get() = this == AVAILABLE
}
