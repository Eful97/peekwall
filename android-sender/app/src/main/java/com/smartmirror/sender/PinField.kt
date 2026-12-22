package com.smartmirror.sender

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import androidx.appcompat.widget.AppCompatEditText
import com.smartmirror.sender.pairing.PinValidator

/** The PIN as one box per digit, like on the TV. Still a plain text field for the keyboard and TalkBack. */
class PinField(context: Context) : AppCompatEditText(context) {

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.field) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = context.getColor(R.color.accent)
    }
    private val digit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.text)
        textSize = 32 * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    init {
        hint = context.getString(R.string.hint_pin)
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(PinValidator.LENGTH))
        background = null
        isCursorVisible = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        minHeight = (72 * density).toInt()
    }

    /** Digits are only added or removed at the end. */
    override fun onSelectionChanged(start: Int, end: Int) {
        super.onSelectionChanged(start, end)
        val length = text?.length ?: return
        if (start != length || end != length) setSelection(length)
    }

    override fun onDraw(canvas: Canvas) {
        val pin = text.toString()
        val gap = 10 * density
        val box = (width - gap * (PinValidator.LENGTH - 1)) / PinValidator.LENGTH
        val inset = border.strokeWidth / 2
        val corner = 18 * density
        val baseline = height / 2f - (digit.ascent() + digit.descent()) / 2
        for (index in 0 until PinValidator.LENGTH) {
            // Always left to right, like the PIN on the TV.
            val left = index * (box + gap) + scrollX
            canvas.drawRoundRect(left, 0f, left + box, height.toFloat(), corner, corner, fill)
            if (isFocused && index == pin.length.coerceAtMost(PinValidator.LENGTH - 1)) {
                canvas.drawRoundRect(left + inset, inset, left + box - inset, height - inset, corner, corner, border)
            }
            if (index < pin.length) canvas.drawText(pin, index, index + 1, left + box / 2, baseline, digit)
        }
    }
}
