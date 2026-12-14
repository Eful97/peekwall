package com.smartmirror.sender.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import com.smartmirror.sender.rtc.VideoProfile

/**
 * MediaProjection → `Surface` → WebRTC capturer.
 *
 * A [VirtualDisplay] mirrors the screen into a `SurfaceTexture` owned by
 * [SurfaceTextureHelper]; every mirrored frame arrives as a texture-backed
 * [org.webrtc.VideoFrame] on the EGL context shared with the encoder factory, so WebRTC's
 * H.264 hardware encoder (MediaCodec) receives it without a CPU colour conversion.
 *
 * `isScreencast` is true: content is screen content, which affects degradation
 * preferences and keyframe behaviour.
 */
class ScreenVideoCapturer(
    private val mediaProjection: MediaProjection,
    private val profile: VideoProfile,
) : VideoCapturer {

    private companion object {
        const val TAG = "ScreenVideoCapturer"
        const val DISPLAY_NAME = "smartmirror-screen"
    }

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null

    @Volatile
    private var running = false

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver,
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
        surfaceTextureHelper.setTextureSize(profile.width, profile.height)
        surfaceTextureHelper.startListening { frame ->
            // Texture frame from the shared EGL context: forward as-is, WebRTC retains it.
            capturerObserver.onFrameCaptured(frame)
        }
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (running) return
        val helper = surfaceTextureHelper ?: run {
            Log.e(TAG, "startCapture before initialize")
            return
        }
        val texture = helper.surfaceTexture ?: run {
            Log.e(TAG, "SurfaceTexture unavailable")
            return
        }
        helper.setTextureSize(width, height)
        val displaySurface = Surface(texture)
        surface = displaySurface
        virtualDisplay = mediaProjection.createVirtualDisplay(
            DISPLAY_NAME,
            width,
            height,
            contextDensityDpi(),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            displaySurface,
            null,
            Handler(Looper.getMainLooper()),
        )
        running = true
        capturerObserver?.onCapturerStarted(true)
    }

    override fun stopCapture() {
        if (!running && virtualDisplay == null) return
        running = false
        virtualDisplay?.release()
        virtualDisplay = null
        surface?.release()
        surface = null
        capturerObserver?.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        // Resizing the existing VirtualDisplay needs no new consent (unlike recreating it).
        val display = virtualDisplay ?: return
        surfaceTextureHelper?.setTextureSize(width, height)
        display.resize(width, height, contextDensityDpi())
    }

    override fun dispose() {
        stopCapture()
        surfaceTextureHelper?.stopListening()
        surfaceTextureHelper = null
        capturerObserver = null
    }

    override fun isScreencast(): Boolean = true

    private fun contextDensityDpi(): Int =
        android.content.res.Resources.getSystem().displayMetrics.densityDpi
}
