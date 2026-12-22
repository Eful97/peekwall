package dev.smartmirror.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** The logo's waves, spreading from the corner of the TV: decoration behind the pairing screen. */
class WavesView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = UiKit.ACCENT }

    override fun onDraw(canvas: Canvas) {
        val unit = UiKit.dp(context, 26).toFloat()
        val bottom = height.toFloat()
        for (ring in 0 until RINGS) {
            val fade = 1f - ring.toFloat() / RINGS
            paint.alpha = (MAX_ALPHA * fade * fade).toInt()
            val radius = (2.2f + 2.2f * ring) * unit
            paint.style = if (ring == 0) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = 1.25f * unit
            canvas.drawCircle(0f, bottom, radius, paint)
        }
    }

    private companion object {
        const val RINGS = 12
        const val MAX_ALPHA = 46
    }
}
