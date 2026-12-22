package com.smartmirror.sender

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.smartmirror.sender.rtc.PhotoViewport
import kotlin.math.abs

/** A photo to pinch, drag and double-tap. Inside a pager it gives the swipe back at its edges. */
class ZoomPhotoView(context: Context) : View(context) {
    var onViewport: ((PhotoViewport) -> Unit)? = null

    var photo: Bitmap? = null
        set(value) {
            field = value
            viewport = PhotoViewport()
            invalidate()
        }

    private var viewport = PhotoViewport()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()

    private val scaling = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomTo(viewport.scale * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        },
    )

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true

            override fun onDoubleTap(event: MotionEvent): Boolean {
                zoomTo(if (viewport.scale > 1f) 1f else DOUBLE_TAP_SCALE, event.x, event.y)
                return true
            }

            override fun onScroll(first: MotionEvent?, now: MotionEvent, dx: Float, dy: Float): Boolean {
                val bitmap = photo ?: return false
                if (viewport.scale == 1f || scaling.isInProgress) return false
                val size = size(bitmap)
                val before = viewport.x
                move(viewport.scale, before + dx / (bitmap.width * size), viewport.y + dy / (bitmap.height * size))
                // Nothing left on this side: let the pager go to the next photo.
                if (viewport.x == before && abs(dx) > abs(dy) && now.pointerCount == 1) {
                    parent.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
        },
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            parent.requestDisallowInterceptTouchEvent(viewport.scale > 1f || event.pointerCount > 1)
        }
        scaling.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (photo != null) move(viewport.scale, viewport.x, viewport.y)
    }

    override fun onDraw(canvas: Canvas) {
        val bitmap = photo ?: return
        val size = size(bitmap)
        matrix.setScale(size, size)
        matrix.postTranslate(width / 2f - viewport.x * bitmap.width * size, height / 2f - viewport.y * bitmap.height * size)
        canvas.drawBitmap(bitmap, matrix, paint)
    }

    fun resetZoom() = move(1f, 0.5f, 0.5f)

    /** Pixels on the screen per photo pixel. */
    private fun size(bitmap: Bitmap, scale: Float = viewport.scale) =
        minOf(width / bitmap.width.toFloat(), height / bitmap.height.toFloat()) * scale

    /** Keeps the point under the fingers where it is. */
    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        val bitmap = photo ?: return
        val scale = target.coerceIn(1f, MAX_SCALE)
        val shift = 1 / size(bitmap) - 1 / size(bitmap, scale)
        move(
            scale,
            viewport.x + (focusX - width / 2f) * shift / bitmap.width,
            viewport.y + (focusY - height / 2f) * shift / bitmap.height,
        )
    }

    private fun move(scale: Float, x: Float, y: Float) {
        val bitmap = photo ?: return
        if (width == 0 || height == 0) return
        val size = size(bitmap, scale)
        val moved = PhotoViewport(
            scale,
            clamp(x, width / (2 * bitmap.width * size)),
            clamp(y, height / (2 * bitmap.height * size)),
        )
        if (moved == viewport) return
        viewport = moved
        invalidate()
        onViewport?.invoke(moved)
    }

    /** [half] is half of what is visible: no black edge while there is photo left to show. */
    private fun clamp(value: Float, half: Float) = if (half >= 0.5f) 0.5f else value.coerceIn(half, 1f - half)

    private companion object {
        const val MAX_SCALE = 8f
        const val DOUBLE_TAP_SCALE = 2.5f
    }
}
