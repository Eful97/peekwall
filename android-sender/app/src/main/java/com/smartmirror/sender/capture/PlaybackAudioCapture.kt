package com.smartmirror.sender.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat

/**
 * `AudioPlaybackCapture` source (Android 10 / API 29+).
 *
 * Captures the device's own media playback at 48 kHz stereo PCM16, the rate WebRTC's
 * Opus encoder expects. Capturing is subject to the source app's
 * `allowAudioPlaybackCapture` policy: DRM video apps opt out, in which case the record
 * returns silence. [Listener.onAudioStatus] reports that condition so the UI can show
 * "Audio unavailable" rather than pretending audio is streaming.
 *
 * Playback capture requires RECORD_AUDIO and a live MediaProjection token.
 */
class PlaybackAudioCapture(
    private val context: Context,
    private val projection: MediaProjection,
    private val listener: Listener,
) {
    interface Listener {
        fun onAudioStatus(status: AudioStatus)
        fun onPcm(samples: ShortArray, count: Int, sampleRate: Int, channels: Int)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "PlaybackAudioCapture"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        private const val SILENCE_WINDOW_MS = 500
        // Require a long, uninterrupted silence *before the first captured sound*:
        // quiet passages in a capturable app must not be reported as DRM.
        private const val SILENCE_WINDOWS_BEFORE_DRM = 8 // 4 s of silence while media plays
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var running = false
    private var playbackCallbackRegistered = false
    private var systemPlaybackActive = false
    @Volatile
    private var lastStatus: AudioStatus = AudioStatus.UNKNOWN

    private var windowPeak = 0
    private var windowStartedAt = 0L
    private var silentWindows = 0

    /** Once real audio has been captured, silence is just silence, not DRM. */
    @Volatile
    private var heardAudio = false

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            // The callback only reports active playback configurations.
            systemPlaybackActive = configs.isNotEmpty()
        }
    }

    /** Starts capture and returns the initial status. Never throws. */
    fun start(): AudioStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return publish(AudioStatus.UNSUPPORTED_OS)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return publish(AudioStatus.UNAVAILABLE_PERMISSION)
        }

        return try {
            val record = buildRecord()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return publish(AudioStatus.UNAVAILABLE_BRIDGE)
            }
            audioRecord = record
            registerPlaybackCallback()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                audioRecord = null
                return publish(AudioStatus.UNAVAILABLE_BRIDGE)
            }
            running = true
            windowStartedAt = System.currentTimeMillis()
            captureThread = Thread({ captureLoop(record) }, "smartmirror-playback-audio").apply {
                isDaemon = true
                start()
            }
            publish(AudioStatus.AVAILABLE)
        } catch (security: SecurityException) {
            Log.w(TAG, "playback capture denied", security)
            publish(AudioStatus.UNAVAILABLE_PERMISSION)
        } catch (unsupported: Exception) {
            // Some OEM builds ship an AudioRecord that rejects playback-capture configs.
            Log.w(TAG, "playback capture unavailable", unsupported)
            publish(AudioStatus.UNAVAILABLE_BRIDGE)
        }
    }

    fun stop() {
        running = false
        // Unblock a read() first; joining before stop() would stall the caller
        // (the main thread) for the whole join timeout.
        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (exception: IllegalStateException) {
                Log.w(TAG, "stopRecording failed", exception)
            }
        }
        captureThread?.let { thread ->
            try {
                thread.join(1_000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        captureThread = null
        audioRecord?.let { record ->
            try {
                record.release()
            } catch (exception: IllegalStateException) {
                Log.w(TAG, "release failed", exception)
            }
        }
        audioRecord = null
        unregisterPlaybackCallback()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun buildRecord(): AudioRecord {
        val configuration = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minimum * 2, 8_192)
        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(configuration)
            .build()
    }

    private fun captureLoop(record: AudioRecord) {
        val samples = ShortArray(2_048)
        while (running) {
            val read = try {
                record.read(samples, 0, samples.size)
            } catch (exception: Exception) {
                if (running) {
                    Log.w(TAG, "AudioRecord.read failed", exception)
                    mainHandler.post { listener.onError("Audio capture stopped: ${exception.message}") }
                }
                break
            }
            if (read <= 0) continue
            listener.onPcm(samples.copyOf(read), read, SAMPLE_RATE, CHANNEL_COUNT)
            trackLevel(samples, read)
        }
    }

    /**
     * Silence detector. If the system is playing media but the capture is all zeros for
     * two seconds, the source app disallows playback capture (DRM / protected content):
     * report "Audio unavailable" once and keep capturing in case the user starts an app
     * that does allow it.
     */
    private fun trackLevel(samples: ShortArray, count: Int) {
        for (index in 0 until count) {
            val value = kotlin.math.abs(samples[index].toInt())
            if (value > windowPeak) windowPeak = value
        }
        val now = System.currentTimeMillis()
        if (now - windowStartedAt < SILENCE_WINDOW_MS) return

        val silent = windowPeak == 0
        windowPeak = 0
        windowStartedAt = now

        if (!silent) {
            heardAudio = true
            silentWindows = 0
            if (lastStatus != AudioStatus.AVAILABLE) publish(AudioStatus.AVAILABLE)
            return
        }
        // A capturable app may simply be quiet. Only a source that never produced a
        // single non-zero sample is treated as protected.
        if (!systemPlaybackActive || heardAudio) return

        silentWindows += 1
        if (silentWindows >= SILENCE_WINDOWS_BEFORE_DRM && lastStatus != AudioStatus.UNAVAILABLE_DRM) {
            publish(AudioStatus.UNAVAILABLE_DRM)
        }
    }

    private fun publish(status: AudioStatus): AudioStatus {
        if (lastStatus != status) {
            lastStatus = status
            mainHandler.post { listener.onAudioStatus(status) }
        }
        return status
    }

    private fun registerPlaybackCallback() {
        if (playbackCallbackRegistered) return
        audioManager?.let { manager ->
            systemPlaybackActive = manager.getActivePlaybackConfigurations().isNotEmpty()
            manager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            playbackCallbackRegistered = true
        }
    }

    private fun unregisterPlaybackCallback() {
        if (!playbackCallbackRegistered) return
        audioManager?.unregisterAudioPlaybackCallback(playbackCallback)
        playbackCallbackRegistered = false
    }
}
