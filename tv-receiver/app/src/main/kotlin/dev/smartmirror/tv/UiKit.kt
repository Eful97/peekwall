package dev.smartmirror.tv

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Tiny view toolkit: the TV UI is built programmatically so the dependency
 * surface stays small and the focus ring is identical on both flavors.
 *
 * Focus is a first-class feature (ARCHITECTURE §1.1): every interactive view
 * gets a 4 dp accent ring, readable from ~3 m.
 */
object UiKit {

    val ACCENT_INK = Color.parseColor("#09090B")
    /** Borders that must be seen (3:1), as opposed to decorative hairlines. */
    val CONTROL = Color.parseColor("#71717A")
    val LINE = Color.parseColor("#27272A")

    val BACKGROUND = Color.parseColor("#09090B")
    val SURFACE = Color.parseColor("#18181B")
    val SURFACE_FOCUSED = Color.parseColor("#27272A")
    val ACCENT = Color.parseColor("#FF6A27")
    val TEXT = Color.parseColor("#FAFAFA")
    val TEXT_DIM = Color.parseColor("#A1A1AA")
    val ERROR = Color.parseColor("#F87171")
    val SUCCESS = Color.parseColor("#4ADE80")

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    fun text(context: Context, sizeSp: Float, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        }

    fun rounded(context: Context, fill: Int, strokeWidthDp: Int = 0, strokeColor: Int = fill): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, 8).toFloat()
            setColor(fill)
            if (strokeWidthDp > 0) setStroke(dp(context, strokeWidthDp), strokeColor)
        }

    /** Deterministic, high-contrast focus ring; no ripple or hover state needed on TV. */
    fun focusableBackground(context: Context): Drawable {
        val focused = rounded(context, SURFACE_FOCUSED, strokeWidthDp = 4, strokeColor = ACCENT)
        val normal = rounded(context, SURFACE, strokeWidthDp = 1, strokeColor = CONTROL)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun focusable(view: View) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.background = focusableBackground(view.context)
    }

    fun pad(view: View, horizontalDp: Int, verticalDp: Int) {
        val context = view.context
        view.setPadding(dp(context, horizontalDp), dp(context, verticalDp), dp(context, horizontalDp), dp(context, verticalDp))
    }
}
