package com.rakib.tappilot.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Small helpers so screens can be built in code (no XML layouts). Colors follow the approved design. */
object Ui {
    const val BG = 0xFFF8F7F4.toInt()
    const val CARD = Color.WHITE
    const val LINE = 0xFFE8E6E1.toInt()
    const val ACC = 0xFF2E6B5E.toInt()
    const val ACC_BG = 0xFFE6F0ED.toInt()
    const val AMBER = 0xFFA06A1A.toInt()
    const val AMBER_BG = 0xFFFBF1E2.toInt()
    const val DANGER = 0xFFB5473A.toInt()
    const val OK = 0xFF2F8A57.toInt()
    const val T1 = 0xFF1C1C1C.toInt()
    const val T2 = 0xFF6B6B6B.toInt()
    const val T3 = 0xFF9A9893.toInt()

    fun dp(ctx: Context, v: Int): Int = (ctx.resources.displayMetrics.density * v).toInt()

    fun bg(ctx: Context, color: Int, radius: Int, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, radius).toFloat()
        if (stroke != 0) setStroke(dp(ctx, 1), stroke)
    }

    fun text(ctx: Context, s: CharSequence, size: Float = 14f, color: Int = T1, bold: Boolean = false, mono: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = size
            setTextColor(color)
            typeface = when {
                mono -> Typeface.MONOSPACE
                bold -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else -> Typeface.DEFAULT
            }
        }

    fun column(ctx: Context, padH: Int = 0, padV: Int = 0): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun card(ctx: Context): LinearLayout = column(ctx, 16, 14).apply {
        background = bg(ctx, CARD, 18, LINE)
    }

    fun lp(ctx: Context, top: Int = 12): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(ctx, top) }

    fun button(ctx: Context, label: String, style: String = "primary", onClick: () -> Unit): Button =
        Button(ctx).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            stateListAnimator = null
            when (style) {
                "primary" -> { setTextColor(Color.WHITE); background = bg(ctx, ACC, 14) }
                "danger" -> { setTextColor(Color.WHITE); background = bg(ctx, DANGER, 14) }
                "ghost" -> { setTextColor(T1); background = bg(ctx, CARD, 14, LINE) }
                "link" -> { setTextColor(ACC); background = null }
            }
            minHeight = dp(ctx, 44)
            setOnClickListener { onClick() }
        }

    fun input(ctx: Context, hint: String, number: Boolean = false): EditText = EditText(ctx).apply {
        this.hint = hint
        textSize = 15f
        setTextColor(T1)
        setHintTextColor(T3)
        background = bg(ctx, CARD, 12, LINE)
        setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        isSingleLine = true
    }

    fun label(ctx: Context, s: String): TextView = text(ctx, s, 12.5f, T2, bold = true).apply {
        setPadding(dp(ctx, 4), dp(ctx, 20), 0, 0)
    }

    fun spacer(ctx: Context, h: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, h))
    }
}
