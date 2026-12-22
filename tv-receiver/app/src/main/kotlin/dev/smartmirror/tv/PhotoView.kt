package dev.smartmirror.tv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.view.View

/** One photo as large as the TV allows, cross-fading from the previous one. */
class PhotoView(context: Context) : View(context) {
    /** A photo and how it is looked at: [x] and [y] are the point at the centre, 0 to 1. */
    private class Shown(val photo: Bitmap, var scale: Float = 1f, var x: Float = 0.5f, var y: Float = 0.5f)

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private var current: Shown? = null
    private var previous: Shown? = null
    private var fade: ValueAnimator? = null

    init {
        setBackgroundColor(Color.BLACK)
        visibility = GONE
    }

    fun show(photo: Bitmap?) {
        fade?.cancel()
        previous = current
        current = photo?.let(::Shown)
        visibility = if (photo == null) GONE else VISIBLE
        if (photo == null) {
            previous = null
            return
        }
        fade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = FADE_MS
            addUpdateListener {
                if (it.animatedFraction == 1f) previous = null
                invalidate()
            }
            start()
        }
    }

    fun setView(scale: Float, x: Float, y: Float) {
        val shown = current ?: return
        shown.scale = if (scale.isFinite()) scale.coerceIn(1f, MAX_SCALE) else 1f
        shown.x = x
        shown.y = y
        clamp(shown)
        invalidate()
    }

    /** 1x, 2x, 3x, then back to the whole photo. */
    fun cycleZoom() {
        val shown = current ?: return
        setView(if (shown.scale >= 3f) 1f else shown.scale + 1f, shown.x, shown.y)
    }

    /** @return false if there was nothing to reset. */
    fun resetZoom(): Boolean {
        if (!isZoomed()) return false
        setView(1f, 0.5f, 0.5f)
        return true
    }

    fun isZoomed() = (current?.scale ?: 1f) > 1f

    fun pan(dx: Int, dy: Int) {
        val shown = current ?: return
        val size = fit(shown) * shown.scale
        setView(
            shown.scale,
            shown.x + dx * PAN_STEP * width / (shown.photo.width * size),
            shown.y + dy * PAN_STEP * height / (shown.photo.height * size),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        current?.let(::clamp)
    }

    override fun onDraw(canvas: Canvas) {
        val alpha = fade?.animatedFraction ?: 1f
        // Letterboxed photos of different shapes: the old one must fade out too.
        previous?.let { draw(canvas, it, 1f - alpha) }
        current?.let { draw(canvas, it, alpha) }
    }

    private fun draw(canvas: Canvas, shown: Shown, alpha: Float) {
        val size = fit(shown) * shown.scale
        matrix.setScale(size, size)
        matrix.postTranslate(width / 2f - shown.x * shown.photo.width * size, height / 2f - shown.y * shown.photo.height * size)
        paint.alpha = (alpha * 255).toInt()
        canvas.drawBitmap(shown.photo, matrix, paint)
    }

    private fun fit(shown: Shown) = minOf(width / shown.photo.width.toFloat(), height / shown.photo.height.toFloat())

    private fun clamp(shown: Shown) {
        if (width == 0 || height == 0) return
        val size = fit(shown) * shown.scale
        shown.x = clamp(shown.x, width / (2 * shown.photo.width * size))
        shown.y = clamp(shown.y, height / (2 * shown.photo.height * size))
    }

    /** [half] is half of what is visible: no black edge while there is photo left to show. */
    private fun clamp(value: Float, half: Float) =
        if (half >= 0.5f || !value.isFinite()) 0.5f else value.coerceIn(half, 1f - half)

    private companion object {
        const val FADE_MS = 220L
        const val MAX_SCALE = 8f
        const val PAN_STEP = 0.15f
    }
}
