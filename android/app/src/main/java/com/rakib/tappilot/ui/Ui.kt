package com.rakib.tappilot.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.rakib.tappilot.Prefs

/** Warm porcelain and burnt orange, with a high-contrast night palette. */
class Palette(
    val dark: Boolean,
    val bg: Int, val surf: Int, val surf2: Int, val line: Int,
    val t1: Int, val t2: Int, val t3: Int,
    val acc: Int, val accBg: Int,
    val amber: Int, val amberBg: Int,
    val danger: Int, val dangerBg: Int,
    val ok: Int, val okBg: Int,
    val ink: Int, val onInk: Int,
)

/** Small helpers so screens can be built in code (no XML layouts). */
object Ui {
    val LIGHT = Palette(
        dark = false,
        bg = 0xFFFFF9F6.toInt(), surf = 0xFFFFFFFF.toInt(), surf2 = 0xFFF9EEE9.toInt(), line = 0xFFE8DDD7.toInt(),
        t1 = 0xFF16161A.toInt(), t2 = 0xFF514B49.toInt(), t3 = 0xFF736862.toInt(),
        acc = 0xFFC43C12.toInt(), accBg = 0xFFFFE9DC.toInt(),
        amber = 0xFFA86400.toInt(), amberBg = 0xFFF6E9D0.toInt(),
        danger = 0xFFC2361F.toInt(), dangerBg = 0xFFF8E3DE.toInt(),
        ok = 0xFF2C7A4B.toInt(), okBg = 0xFFE0EFE5.toInt(),
        ink = 0xFF16161A.toInt(), onInk = 0xFFF8F5EE.toInt(),
    )
    val DARK = Palette(
        dark = true,
        bg = 0xFF121319.toInt(), surf = 0xFF20222C.toInt(), surf2 = 0xFF272A35.toInt(), line = 0xFF434451.toInt(),
        t1 = 0xFFFFF7F0.toInt(), t2 = 0xFFD5CBC5.toInt(), t3 = 0xFFBCB4B2.toInt(),
        acc = 0xFFFF986E.toInt(), accBg = 0xFF482A24.toInt(),
        amber = 0xFFE5A33C.toInt(), amberBg = 0xFF33270F.toInt(),
        danger = 0xFFF07560.toInt(), dangerBg = 0xFF3A1C16.toInt(),
        ok = 0xFF5DC48B.toInt(), okBg = 0xFF15301F.toInt(),
        ink = 0xFFFFF7F0.toInt(), onInk = 0xFF121319.toInt(),
    )

    @Volatile
    var p: Palette = LIGHT
        private set

    /** Picks light or dark from the Theme setting (System follows the phone). */
    fun resolve(ctx: Context): Palette {
        val dark = when (Prefs.theme) {
            "dark" -> true
            "light" -> false
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        p = if (dark) DARK else LIGHT
        return p
    }

    val BG get() = p.bg
    val CARD get() = p.surf
    val LINE get() = p.line
    val ACC get() = p.acc
    val ACC_BG get() = p.accBg
    val AMBER get() = p.amber
    val AMBER_BG get() = p.amberBg
    val DANGER get() = p.danger
    val OK get() = p.ok
    val T1 get() = p.t1
    val T2 get() = p.t2
    val T3 get() = p.t3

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
                bold -> Typeface.create("sans-serif", Typeface.BOLD)
                else -> Typeface.DEFAULT
            }
        }

    /** Small spaced capitals used above sections. */
    fun caps(ctx: Context, s: String, color: Int = T3): TextView = text(ctx, s.uppercase(), 11f, color, bold = true).apply {
        letterSpacing = 0.08f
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
        background = bg(ctx, CARD, 21, LINE)
        elevation = dp(ctx, 1).toFloat()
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
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            when (style) {
                "primary" -> { setTextColor(p.onInk); background = bg(ctx, p.ink, 16) }
                "accent" -> { setTextColor(if (p.dark) p.onInk else Color.WHITE); background = bg(ctx, p.acc, 16) }
                "danger" -> { setTextColor(if (p.dark) p.onInk else Color.WHITE); background = bg(ctx, p.danger, 16) }
                "ghost" -> { setTextColor(T1); background = bg(ctx, CARD, 12, LINE) }
                "link" -> { setTextColor(ACC); background = null }
            }
            minHeight = dp(ctx, 44)
            minimumHeight = dp(ctx, 44)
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

    fun label(ctx: Context, s: String): TextView = caps(ctx, s).apply {
        setPadding(dp(ctx, 4), dp(ctx, 22), 0, dp(ctx, 2))
    }

    fun spacer(ctx: Context, h: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, h))
    }

    /** A drawable from res/drawable by name, tinted. Null if missing (keeps code free of R). */
    fun icon(ctx: Context, name: String, color: Int, sizeDp: Int = 22): ImageView? {
        val id = ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
        if (id == 0) return null
        return ImageView(ctx).apply {
            setImageResource(id)
            imageTintList = ColorStateList.valueOf(color)
            layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        }
    }

    /** The app logo (not tinted). */
    fun logo(ctx: Context, sizeDp: Int): View {
        val id = ctx.resources.getIdentifier("ic_logo", "drawable", ctx.packageName)
        if (id == 0) return View(ctx).apply { background = bg(ctx, p.ink, sizeDp / 4) }
        return ImageView(ctx).apply { setImageResource(id) }
    }

    /** Small rounded square with an icon, used for copy buttons. */
    fun iconButton(ctx: Context, name: String, fallback: String, onClick: () -> Unit): View {
        val box = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER
            background = bg(ctx, CARD, 12, LINE)
            setOnClickListener { onClick() }
            contentDescription = fallback
        }
        val ic = icon(ctx, name, T1, 18)
        if (ic != null) box.addView(ic) else box.addView(text(ctx, fallback, 12.5f, T1, bold = true))
        return box
    }

    /** On/off switch drawn flat. */
    fun toggle(ctx: Context, on: Boolean, onChange: (Boolean) -> Unit): View {
        val track = LinearLayout(ctx).apply {
            gravity = if (on) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
            background = bg(ctx, if (on) p.acc else p.surf2, 14, if (on) 0 else LINE)
            setPadding(dp(ctx, 3), 0, dp(ctx, 3), 0)
            setOnClickListener { onChange(!on) }
        }
        track.addView(View(ctx).apply { background = bg(ctx, if (on) 0xFFFFFFFF.toInt() else p.t3, 11) },
            LinearLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22)))
        track.layoutParams = LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 28))
        return track
    }

    /** Segmented choice. The selected item is filled with [selColor]. */
    fun segmented(ctx: Context, items: List<Pair<String, String>>, selected: String, selColor: (String) -> Int = { p.ink },
                  textSize: Float = 13.5f, onPick: (String) -> Unit): LinearLayout {
        val seg = row(ctx).apply {
            background = bg(ctx, CARD, 14, LINE)
            setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
        }
        for ((key, label) in items) {
            val sel = key == selected
            val fill = selColor(key)
            val fg = if (!sel) T2 else if (fill == p.ink || p.dark) p.onInk else 0xFFFFFFFF.toInt()
            val t = text(ctx, label, textSize, fg, bold = sel).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(ctx, 10), 0, dp(ctx, 10))
                if (sel) background = bg(ctx, fill, 10)
                setOnClickListener { onPick(key) }
            }
            seg.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        return seg
    }

    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = dp(ctx, 4); bottomMargin = dp(ctx, 4)
        }
    }
}

