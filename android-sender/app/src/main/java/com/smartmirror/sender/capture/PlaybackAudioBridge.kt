package com.smartmirror.sender.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer

/**
 * Seam between `AudioPlaybackCapture` PCM and WebRTC's audio input.
 *
 * **Why a seam at all:** the stock `io.github.webrtc-sdk:android` prebuilt records from
 * an internal `AudioRecord` built on a `MediaRecorder.AudioSource` constant, and
 * `org.webrtc.AudioSource` accepts no PCM. It does however expose
 * `JavaAudioDeviceModule.Builder.setAudioBufferCallback(...)`: the callback is invoked on
 * the `WebRtcAudioRecord` thread *after* the `AudioRecord` read and *before*
 * `nativeDataIsRecorded`, and whatever it writes into the direct `ByteBuffer` is what the
 * encoder sees. [PlaybackAudioDeviceModule] uses that hook to overwrite the recorded
 * buffer with playback-capture PCM, which is therefore "the microphone input" as far as
 * the peer connection is concerned.
 *
 * This interface is intentionally thin so both halves are unit-testable on the JVM:
 * [renderPlaybackPcm] never touches `android.*` (it writes into a plain `ByteBuffer`).
 *
 * Availability is a pure function of the OS level and the `RECORD_AUDIO` grant:
 * `AudioPlaybackCapture` needs API 29+ and the permission; the per-app
 * `allowAudioPlaybackCapture` policy is decided at runtime by
 * [PlaybackAudioCapture]'s DRM detector, not here.
 */
interface PlaybackAudioBridge {
    /** True when playback capture can be bridged into WebRTC on this device/session. */
    val isAvailable: Boolean

    /** Source sample rate of the capture PCM (Android's playback capture is 48 kHz). */
    val sampleRate: Int

    /** Source channel count of the capture PCM (Android's playback capture is stereo). */
    val channelCount: Int

    /** Copy captured PCM into the queue the ADM drains; safe to call from any thread. */
    fun onCaptureSamples(samples: ShortArray, count: Int)

    /**
     * Fill [destination] with [bytesRequested] bytes of PCM16 in the ADM's requested
     * layout, padding with silence when capture has no data. Always writes exactly
     * [bytesRequested] bytes and returns that count.
     */
    fun renderPlaybackPcm(
        destination: ByteBuffer,
        bytesRequested: Int,
        channelCount: Int,
        sampleRate: Int,
    ): Int

    /** Drop buffered PCM (capture stopped or restarted). */
    fun reset()
}

/** Result of the static availability check, mapped to [AudioStatus] by the capture side. */
enum class PlaybackAudioAvailability {
    AVAILABLE,
    UNSUPPORTED_OS,
    PERMISSION_DENIED,
}

class PlaybackAudioBridgeImpl internal constructor(
    override val isAvailable: Boolean,
) : PlaybackAudioBridge {

    private val queue = PlaybackPcmQueue(
        sourceSampleRate = PlaybackAudioBridges.SAMPLE_RATE,
        sourceChannels = PlaybackAudioBridges.CHANNEL_COUNT,
    )

    override val sampleRate: Int = PlaybackAudioBridges.SAMPLE_RATE
    override val channelCount: Int = PlaybackAudioBridges.CHANNEL_COUNT

    override fun onCaptureSamples(samples: ShortArray, count: Int) {
        if (!isAvailable) return
        queue.write(samples, count)
    }

    override fun renderPlaybackPcm(
        destination: ByteBuffer,
        bytesRequested: Int,
        channelCount: Int,
        sampleRate: Int,
    ): Int = queue.readInto(destination, bytesRequested, channelCount, sampleRate)

    override fun reset() = queue.reset()

    /** Buffered frames, exposed for diagnostics/tests. */
    fun bufferedFrames(): Long = queue.bufferedFrames()
}

object PlaybackAudioBridges {
    /** `AudioPlaybackCaptureConfiguration` is Android 10 / API 29. */
    const val MIN_SDK = 29
    const val SAMPLE_RATE = 48_000
    const val CHANNEL_COUNT = 2

    /** Pure decision, unit-tested without an Android runtime. */
    fun availability(sdkInt: Int, recordAudioGranted: Boolean): PlaybackAudioAvailability =
        when {
            sdkInt < MIN_SDK -> PlaybackAudioAvailability.UNSUPPORTED_OS
            !recordAudioGranted -> PlaybackAudioAvailability.PERMISSION_DENIED
            else -> PlaybackAudioAvailability.AVAILABLE
        }

    /**
     * Bridge for the current process. When unavailable the caller (RtcClient) falls back
     * to the stock ADM so the video path is untouched.
     */
    fun create(context: Context): PlaybackAudioBridge {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val availability = availability(Build.VERSION.SDK_INT, granted)
        return PlaybackAudioBridgeImpl(availability == PlaybackAudioAvailability.AVAILABLE)
    }
}
