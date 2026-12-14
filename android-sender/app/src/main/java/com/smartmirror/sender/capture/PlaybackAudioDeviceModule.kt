package com.smartmirror.sender.capture

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.MediaRecorder
import android.util.Log
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer

/**
 * Custom [AudioDeviceModule] that makes `AudioPlaybackCapture` PCM the microphone input
 * of the peer connection, built on the stock prebuilt's public extension point.
 *
 * ### Why this works with `io.github.webrtc-sdk:android` 137.7151.05
 *
 * The prebuilt's `JavaAudioDeviceModule` records through
 * `org.webrtc.audio.WebRtcAudioRecord`, whose loop is:
 *
 * 1. `AudioRecord.read(directByteBuffer, capacity)` — the platform source;
 * 2. **`AudioBufferCallback.onBuffer(buffer, format, channels, rate, bytesRead, ts)`** —
 *    public hook (`JavaAudioDeviceModule.Builder.setAudioBufferCallback`);
 * 3. `nativeDataIsRecorded(nativeAudioRecord, buffer.capacity(), ts)` — the bytes handed
 *    to the native ADM, i.e. what Opus encodes.
 *
 * Step 2 is the documented, public seam that `AudioSource` lacks. [PlaybackPcmInjector]
 * rewrites the direct buffer with playback-capture PCM; the native side reads the same
 * buffer address, so the encoder never sees microphone audio. The platform `AudioRecord`
 * still runs (Android has no other way to clock a recording session); its samples are
 * discarded.
 *
 * Everything else (playout `AudioTrack`, native pointer, mute switches) is delegated to
 * a stock [JavaAudioDeviceModule] so the video path and ADM lifecycle are unchanged.
 *
 * ### Format
 *
 * Input is requested at 48 kHz stereo PCM16 — the format `AudioPlaybackCapture` produces
 * — so no resampling is required in the steady state. [PlaybackAudioBridge.renderPlaybackPcm]
 * still adapts if the ADM asks for a different rate/channel count.
 */
class PlaybackAudioDeviceModule private constructor(
    private val delegate: JavaAudioDeviceModule,
    val bridge: PlaybackAudioBridge,
) : AudioDeviceModule by delegate {

    companion object {
        private const val TAG = "PlaybackAudioDeviceModule"

        /**
         * Builds the module, or returns `null` when playback capture cannot be bridged
         * (unsupported OS, `RECORD_AUDIO` denied). `RtcClient` then falls back to the
         * stock ADM and advertises no audio.
         */
        fun create(context: Context, bridge: PlaybackAudioBridge): PlaybackAudioDeviceModule? {
            if (!bridge.isAvailable) {
                Log.i(TAG, "playback-capture bridge unavailable; using stock audio input")
                return null
            }
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            return try {
                val module = JavaAudioDeviceModule.builder(context)
                    .setAudioAttributes(attributes)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setInputSampleRate(bridge.sampleRate)
                    .setOutputSampleRate(PlaybackAudioBridges.SAMPLE_RATE)
                    .setUseStereoInput(bridge.channelCount == 2)
                    .setUseStereoOutput(false)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
                    .setAudioBufferCallback(PlaybackPcmInjector(bridge))
                    .createAudioDeviceModule()
                Log.i(
                    TAG,
                    "audio device module ready: playback PCM injected at " +
                        "${bridge.sampleRate} Hz x${bridge.channelCount}",
                )
                PlaybackAudioDeviceModule(module, bridge)
            } catch (exception: Exception) {
                // A device whose AudioRecord refuses the requested config must not take
                // the video path down with it.
                Log.e(TAG, "playback-capture audio device module failed; audio disabled", exception)
                null
            }
        }
    }
}

/**
 * Replaces the recorded buffer with playback-capture PCM.
 *
 * Runs on WebRTC's `AudioRecordThread` at the `AudioRecord` cadence (10 ms buffers), so it
 * must be allocation-free and must always fill the whole buffer. Returns a fresh
 * timestamp; the native ADM ignores it but the Java thread propagates it.
 */
internal class PlaybackPcmInjector(
    private val bridge: PlaybackAudioBridge,
) : JavaAudioDeviceModule.AudioBufferCallback {

    private companion object {
        /**
         * WebRTC's Java audio record reads 10 ms buffers. If the platform `AudioRecord`
         * ever fails to initialise, `WebRtcAudioRecord` falls back to a tight loop with
         * no `AudioRecord` read; without this guard the queue would be drained at CPU
         * speed and the encoder would receive time-compressed audio. The threshold is
         * far below the 10 ms cadence so normal scheduling jitter is not affected.
         */
        const val MIN_BUFFER_INTERVAL_NS = 2_000_000L
    }

    @Volatile
    private var loggedFirstBuffer = false

    @Volatile
    private var loggedThrottle = false

    private var lastInjectionNanos = 0L

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        timestampNs: Long,
    ): Long {
        buffer.clear()
        val capacity = buffer.capacity()
        val now = System.nanoTime()
        val tooFast = lastInjectionNanos != 0L && now - lastInjectionNanos < MIN_BUFFER_INTERVAL_NS
        val inject = !tooFast &&
            audioFormat == AudioFormat.ENCODING_PCM_16BIT &&
            bridge.isAvailable
        if (tooFast && !loggedThrottle) {
            loggedThrottle = true
            Log.w(
                "PlaybackAudioDeviceModule",
                "audio input buffers arriving faster than real time; pacing playback PCM",
            )
        }
        if (inject) {
            lastInjectionNanos = now
            bridge.renderPlaybackPcm(buffer, capacity, channelCount, sampleRate)
        }
        // Any bytes the bridge did not produce (silence, non-PCM16 format, partial
        // frame) must be real zeros: an underrun must never forward stale memory.
        while (buffer.position() < capacity) {
            buffer.put(0)
        }
        buffer.position(0)
        buffer.limit(capacity)

        if (inject && !loggedFirstBuffer) {
            loggedFirstBuffer = true
            Log.i(
                "PlaybackAudioDeviceModule",
                "injecting playback PCM into WebRTC audio input " +
                    "(${sampleRate} Hz x$channelCount, $capacity bytes/buffer)",
            )
        }
        return now
    }
}
