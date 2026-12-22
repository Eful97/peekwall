package dev.smartmirror.tv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/**
 * Video surface. org.webrtc's SurfaceViewRenderer draws directly from the
 * decoder's SurfaceTexture, so the H.264 frames never round-trip through a
 * Bitmap. On disconnect the last frame stays visible (ARCHITECTURE §6: "holds
 * the last frame"), which is exactly SurfaceViewRenderer's behavior.
 *
 * Audio is rendered by the JavaAudioDeviceModule owned by [RtcReceiver]; there is
 * no separate audio view.
 */
class PlayerScreen(context: Context) : FrameLayout(context) {

    private val renderer = SurfaceViewRenderer(context)
    private val placeholder = TextView(context).apply {
        setText(R.string.waiting_video)
        setTextColor(UiKit.TEXT_DIM)
        textSize = 18f
        gravity = Gravity.CENTER
    }

    private val zoomHint = TextView(context).apply {
        setText(R.string.zoom_hint)
        setTextColor(UiKit.TEXT)
        textSize = 14f
        background = UiKit.rounded(context, UiKit.SURFACE)
        UiKit.pad(this, 16, 8)
        visibility = GONE
    }
    private var zoom = 1f

    private var attachedTrack: VideoTrack? = null
    private var pendingTrack: VideoTrack? = null
    private var rendererReady = false

    val hasVideo get() = attachedTrack != null || pendingTrack != null

    init {
        setBackgroundColor(Color.BLACK)
        addView(
            renderer,
            // WRAP_CONTENT: the renderer sizes itself to the video, so a portrait phone is not cropped.
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        addView(
            placeholder,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            zoomHint,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = UiKit.dp(context, 24) },
        )
        // The view only changes size when the picture changes shape (phone rotated).
        renderer.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if ((r - l > b - t) != (oldR - oldL > oldB - oldT)) resetZoom()
        }
    }

    /**
     * Initialise the renderer with the receiver's EglBase context. Called again for
     * every new session: the receiver releases its EglBase on teardown, so a renderer
     * bound to the old context could not draw the new decoder's textures.
     */
    fun initRenderer(eglContext: EglBase.Context?) {
        if (rendererReady || eglContext == null) return
        renderer.init(eglContext, null)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)
        renderer.setMirror(false)
        rendererReady = true
        pendingTrack?.let { attach(it) }
    }

    fun attach(track: VideoTrack?) {
        if (track != null && attachedTrack === track && rendererReady) return
        attachedTrack?.removeSink(renderer)
        attachedTrack = null
        if (track == null) {
            pendingTrack = null
            placeholder.visibility = VISIBLE
            return
        }
        if (!rendererReady) {
            pendingTrack = track
            placeholder.setText(R.string.waiting_video)
            placeholder.visibility = VISIBLE
            return
        }
        pendingTrack = null
        attachedTrack = track
        track.addSink(renderer)
        placeholder.visibility = GONE
        zoomHint.visibility = VISIBLE
        zoomHint.postDelayed({ zoomHint.visibility = GONE }, 6_000)
    }

    /** 1x, 2x, 3x, then back to the whole picture. */
    fun cycleZoom() = setZoom(if (zoom >= 3f) 1f else zoom + 1f)

    /** @return false if there was nothing to reset. */
    fun resetZoom(): Boolean {
        if (zoom == 1f) return false
        setZoom(1f)
        return true
    }

    /** Move the view over the picture; (1, 0) looks further right. @return false when not zoomed. */
    fun pan(dx: Int, dy: Int): Boolean {
        if (zoom == 1f) return false
        renderer.translationX -= dx * width * PAN_STEP
        renderer.translationY -= dy * height * PAN_STEP
        clampPan()
        return true
    }

    private fun setZoom(value: Float) {
        // Keep the same spot in the middle of the screen while the scale changes.
        val ratio = value / zoom
        zoom = value
        renderer.scaleX = value
        renderer.scaleY = value
        renderer.translationX *= ratio
        renderer.translationY *= ratio
        clampPan()
    }

    private fun clampPan() {
        val maxX = maxOf(0f, (renderer.width * zoom - width) / 2)
        val maxY = maxOf(0f, (renderer.height * zoom - height) / 2)
        renderer.translationX = renderer.translationX.coerceIn(-maxX, maxX)
        renderer.translationY = renderer.translationY.coerceIn(-maxY, maxY)
    }

    fun showPlaceholder(message: String) {
        placeholder.text = message
        placeholder.visibility = VISIBLE
    }

    private companion object {
        const val PAN_STEP = 0.15f
    }

    fun release() {
        attachedTrack?.removeSink(renderer)
        attachedTrack = null
        pendingTrack = null
        if (rendererReady) {
            renderer.release()
            rendererReady = false
        }
    }
}
