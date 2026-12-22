package com.smartmirror.sender

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min

/**
 * The TV, drawn as a TV with the logo's waves. The same object is searched for, found,
 * connected and finally lit, so its look alone tells the state of the session.
 */
class ScreenView(context: Context) : FrameLayout(context) {

    enum class Look(@ColorRes val fill: Int, @ColorRes val waves: Int, @ColorRes val ink: Int, val moving: Boolean) {
        SEARCHING(R.color.surface, R.color.text_muted, R.color.text, true),
        READY(R.color.surface, R.color.accent, R.color.text, false),
        CONNECTING(R.color.surface, R.color.accent, R.color.text, true),

        /** Never animated: every redraw would be captured, encoded and sent to the TV. */
        LIVE(R.color.accent, R.color.accent_ink, R.color.accent_ink, false),
        RECONNECTING(R.color.surface, R.color.warning, R.color.text, true),
    }

    private val density = resources.displayMetrics.density
    private val corner = 24 * density
    private val stand = 16 * density
    private val shape = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = context.getColor(R.color.line)
    }
    private val standPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.line) }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var progress = 0f
    private var animator: ValueAnimator? = null

    private val titleView = TextView(context).apply {
        textSize = 24f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = -0.02f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val captionView = TextView(context).apply { textSize = 15f }

    var look = Look.SEARCHING
        set(value) {
            field = value
            titleView.setTextColor(context.getColor(value.ink))
            captionView.setTextColor(context.getColor(if (value == Look.LIVE) value.ink else R.color.text_muted))
            updateAnimation()
            invalidate()
        }

    init {
        setWillNotDraw(false)
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val side = (22 * density).toInt()
            setPadding(side, side, side, side)
            addView(titleView)
            addView(captionView)
        }
        addView(texts)
        look = Look.SEARCHING
    }

    fun setTexts(title: CharSequence?, caption: CharSequence?) {
        titleView.text = title
        captionView.text = caption
    }

    fun onTap(action: () -> Unit) {
        val mask = GradientDrawable().apply {
            cornerRadius = corner
            setColor(-1)
        }
        foreground = RippleDrawable(
            ColorStateList.valueOf(context.getColor(R.color.ripple)),
            null,
            InsetDrawable(mask, 0, 0, 0, stand.toInt()),
        )
        isFocusable = true
        setOnClickListener { action() }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val height = min(MeasureSpec.getSize(widthSpec) * 0.58f, 230 * density).toInt()
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val half = borderPaint.strokeWidth / 2
        shape.reset()
        shape.addRoundRect(half, half, w - half, h - stand, corner, corner, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val bottom = height - stand
        val center = width / 2f
        canvas.drawRect(center - 12 * density, bottom, center + 12 * density, height - 4 * density, standPaint)
        canvas.drawRoundRect(
            center - 48 * density, height - 6 * density, center + 48 * density, height.toFloat(),
            3 * density, 3 * density, standPaint,
        )
        fillPaint.color = context.getColor(look.fill)
        canvas.drawPath(shape, fillPaint)
        canvas.save()
        canvas.clipPath(shape)
        drawWaves(canvas, 22 * density, bottom - 22 * density)
        canvas.restore()
        if (look != Look.LIVE) canvas.drawPath(shape, borderPaint)
    }

    /** A quarter disc and two bands as in the logo, then faint ones across the screen. */
    private fun drawWaves(canvas: Canvas, x: Float, y: Float) {
        val unit = 9 * density
        wavePaint.color = context.getColor(look.waves)
        for (ring in 0..9) {
            val strength = if (look.moving) wave(progress - ring / 6f) else 1f
            val alpha = if (ring < 3) 0.25f + 0.75f * strength else 0.07f * strength
            wavePaint.alpha = (alpha * 255).toInt()
            if (ring == 0) {
                wavePaint.style = Paint.Style.FILL
                val radius = 2.2f * unit
                canvas.drawArc(x - radius, y - radius, x + radius, y + radius, -90f, 90f, true, wavePaint)
            } else {
                wavePaint.style = Paint.Style.STROKE
                wavePaint.strokeWidth = 1.25f * unit
                val radius = (2.2f + 2.2f * ring) * unit
                if (ring < 3) {
                    canvas.drawArc(x - radius, y - radius, x + radius, y + radius, -90f, 90f, false, wavePaint)
                } else {
                    canvas.drawCircle(x, y, radius, wavePaint)
                }
            }
        }
    }

    private fun wave(phase: Float) = (0.5 + 0.5 * cos(2 * PI * phase)).toFloat()

    private fun updateAnimation() {
        animator?.cancel()
        animator = null
        progress = 0f
        if (!look.moving || !isAttachedToWindow || !isShown || !ValueAnimator.areAnimatorsEnabled()) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_800
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
