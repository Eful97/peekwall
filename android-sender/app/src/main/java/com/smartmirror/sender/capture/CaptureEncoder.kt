package com.smartmirror.sender.capture

import android.content.Context
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import com.smartmirror.sender.rtc.VideoProfile
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Owns the capture side of the sender:
 *
 * - **Video:** MediaProjection → VirtualDisplay → `Surface` (SurfaceTexture) →
 *   [ScreenVideoCapturer] → WebRTC video source → H.264 hardware encoder (MediaCodec),
 *   forced to Constrained Baseline / `packetization-mode=1` by [com.smartmirror.sender.rtc.SdpMunger].
 * - **Audio:** AudioPlaybackCapture → 48 kHz stereo PCM16 → [PlaybackAudioBridge] →
 *   [PlaybackAudioDeviceModule] (the ADM's `AudioBufferCallback` overwrites the recorded
 *   buffer) → WebRTC audio source → Opus. The bridge decides availability; the DRM
 *   status from [PlaybackAudioCapture] still gates the UI message.
 *
 * All WebRTC objects created here are released by [stop]; the factory and EglBase are
 * owned by the caller (`SenderController`).
 */
class CaptureEncoder(
    private val context: Context,
    private val eglBase: EglBase,
    private val profile: VideoProfile,
    private val listener: Listener,
    private val audioBridge: PlaybackAudioBridge,
) {
    interface Listener {
        fun onAudioStatus(status: AudioStatus)
        fun onError(message: String)
    }

    data class Tracks(val video: VideoTrack, val audio: AudioTrack?)

    private companion object {
        const val TAG = "CaptureEncoder"
        const val VIDEO_TRACK_ID = "smartmirror-video"
        const val AUDIO_TRACK_ID = "smartmirror-audio"
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var capturer: ScreenVideoCapturer? = null

    private var playoutCapture: PlaybackAudioCapture? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private var started = false
    private var lastAudioStatus: AudioStatus = AudioStatus.UNKNOWN

    val audioStatus: AudioStatus get() = lastAudioStatus

    /** True only when an audio track carrying playback audio was actually created. */
    val isAudioStreaming: Boolean get() = audioTrack != null

    fun start(projection: MediaProjection, factory: PeerConnectionFactory): Tracks {
        check(!started) { "CaptureEncoder.start called twice" }
        started = true
        val safeProfile = profile.normalized()

        val source = factory.createVideoSource(true) // isScreencast = true
        videoSource = source
        val track = factory.createVideoTrack(VIDEO_TRACK_ID, source)
        videoTrack = track

        val helper = SurfaceTextureHelper.create("SmartMirrorCapture", eglBase.eglBaseContext)
        surfaceHelper = helper
        val screenCapturer = ScreenVideoCapturer(projection, safeProfile)
        capturer = screenCapturer
        screenCapturer.initialize(helper, context, source.capturerObserver)
        val (width, height) = screenSize(safeProfile, context.resources.configuration.orientation)
        screenCapturer.startCapture(width, height, safeProfile.fps)
        Log.i(TAG, "video capture started ${width}x$height@${safeProfile.fps}")

        startAudio(projection, factory)
        return Tracks(track, audioTrack)
    }

    /** Call after a rotation / fold so the video follows the screen's shape. */
    fun resize(orientation: Int) {
        val safeProfile = profile.normalized()
        val (width, height) = screenSize(safeProfile, orientation)
        Log.i(TAG, "screen changed (orientation=$orientation) -> ${width}x$height")
        capturer?.changeCaptureFormat(width, height, safeProfile.fps)
    }

    /** The real screen's aspect ratio, long edge capped by the profile: no black bars. */
    /** Orientation comes from the caller: display metrics can lag a rotation. */
    private fun screenSize(limit: VideoProfile, orientation: Int): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
            .getRealMetrics(metrics)
        val longEdge = maxOf(limit.width, limit.height)
        val screenLong = maxOf(metrics.widthPixels, metrics.heightPixels, 1)
        val screenShort = minOf(metrics.widthPixels, metrics.heightPixels)
        // Multiples of 16 keep hardware encoders happy.
        val shortEdge = maxOf(longEdge * screenShort / screenLong / 16 * 16, 16)
        return if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            longEdge to shortEdge
        } else {
            shortEdge to longEdge
        }
    }

    fun stop() {
        if (!started && videoTrack == null) return
        started = false

        playoutCapture?.stop()
        playoutCapture = null
        audioBridge.reset()

        capturer?.let { active ->
            try {
                active.stopCapture()
            } catch (exception: Exception) {
                Log.w(TAG, "stopCapture failed", exception)
            }
            active.dispose()
        }
        capturer = null

        surfaceHelper?.dispose()
        surfaceHelper = null

        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null

        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
    }

    private fun startAudio(projection: MediaProjection, factory: PeerConnectionFactory) {
        val capture = PlaybackAudioCapture(
            context = context,
            projection = projection,
            listener = object : PlaybackAudioCapture.Listener {
                override fun onAudioStatus(status: AudioStatus) {
                    lastAudioStatus = status
                    listener.onAudioStatus(status)
                }

                override fun onPcm(samples: ShortArray, count: Int, sampleRate: Int, channels: Int) {
                    // The ADM drains this queue from WebRTC's audio thread and feeds it
                    // to the Opus encoder; see PlaybackAudioDeviceModule.
                    audioBridge.onCaptureSamples(samples, count)
                }

                override fun onError(message: String) {
                    Log.w(TAG, message)
                    listener.onError(message)
                }
            },
        )
        playoutCapture = capture
        lastAudioStatus = capture.start()

        if (audioBridge.isAvailable && lastAudioStatus.isUsable) {
            // Opus comes from WebRTC's audio source/encoder at 48 kHz. The factory was
            // built with PlaybackAudioDeviceModule, whose AudioBufferCallback replaces the
            // recorded buffer with the PCM fed above.
            val source = factory.createAudioSource(MediaConstraints())
            audioSource = source
            audioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, source)
            Log.i(TAG, "audio track created (playback capture bridged into the ADM)")
        } else if (!audioBridge.isAvailable) {
            Log.i(TAG, "audio track disabled: playback-capture bridge unavailable")
        } else {
            Log.i(TAG, "audio track disabled: capture status ${lastAudioStatus.name}")
        }

        notifyAudioStatus(lastAudioStatus)
    }

    private fun notifyAudioStatus(status: AudioStatus) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onAudioStatus(status)
        } else {
            mainHandler.post { listener.onAudioStatus(status) }
        }
    }
}
