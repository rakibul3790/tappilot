package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import org.json.JSONObject
import kotlin.math.sin

/**
 * Small text pill beside the round button: what the AI is doing right now ("Opening Settings…").
 * Shown only while the AI works (not on Pause, Take control or after the task). Sits on the left of
 * the button when the button is on the right half of the screen. Never takes touches.
 * Never shows typed text: type_text always reads "Typing…".
 */
object ActivityPill {
    private const val MAX = 32
    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: PillView? = null
    private var lp: WindowManager.LayoutParams? = null
    @Volatile private var text = ""

    fun attach(s: PhoneAccessibilityService) { svc = s }
    fun detach() { remove(); svc = null; text = "" }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)
    private fun dp(v: Float): Int = ((svc?.resources?.displayMetrics?.density ?: 3f) * v).toInt()

    /** Plain words for one step. Any thread. */
    fun textFor(tool: String, args: JSONObject): String {
        val raw = when {
            tool == "type_text" -> "Typing…"
            args.optString("intent").isNotBlank() -> args.optString("intent")
            else -> when (tool) {
                "tap", "tap_text" -> "Tapping…"
                "long_press" -> "Long pressing…"
                "swipe" -> "Swiping…"
                "scroll" -> "Scrolling ${args.optString("direction").ifBlank { "" }}…".replace(" …", "…")
                "open_app" -> "Opening ${args.optString("name")}…"
                "open_url" -> "Opening a link…"
                "press_key" -> when (args.optString("key")) {
                    "home" -> "Going home…"; "back" -> "Going back…"; "recents" -> "Opening recent apps…"
                    else -> "Pressing ${args.optString("key")}…"
                }
                "get_screen" -> "Reading the screen…"
                "screenshot" -> "Looking at the screen…"
                "list_apps" -> "Checking your apps…"
                "wait_for_text" -> "Waiting…"
                else -> "Working…"
            }
        }
        val one = raw.replace(Regex("\\s+"), " ").trim()
        return if (one.length > MAX) one.take(MAX - 1).trimEnd() + "…" else one
    }

    /** A step started (Control task). Any thread. */
    fun step(s: String) {
        text = s
        main.post { refresh() }
    }

    /** Task state changed (pause, take control, end). Any thread. */
    fun update() = main.post {
        if (AiSession.state == AiSession.State.IDLE) text = ""
        refresh()
    }

    fun lookChanged() = main.post { view?.invalidate() }

    fun setHiddenForShot(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    /** The round button moved, showed or hid. Main thread. */
    fun follow() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { follow() }; return }
        refresh()
    }

    private fun wanted(): Boolean =
        Prefs.activityText && text.isNotEmpty() && AiSession.state == AiSession.State.RUNNING &&
            ModeManager.mode == Mode.CONTROL && BubbleOverlay.bubbleRect() != null

    private fun refresh() {
        if (!wanted()) { view?.fadeOut { remove() }; return }
        val v = ensure() ?: return
        v.show(text)
        place()
    }

    private fun ensure(): PillView? {
        view?.let { return it }
        val s = svc ?: return null
        val w = wm() ?: return null
        val v = PillView(s)
        val p = WindowManager.LayoutParams(
            dp(80f), dp(34f),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot activity"
        }
        try { w.addView(v, p) } catch (e: Exception) { return null }
        view = v; lp = p
        return v
    }

    /** Next to the button: left side when the button is on the right half, else right side. */
    private fun place() {
        val v = view ?: return
        val p = lp ?: return
        val b = BubbleOverlay.bubbleRect() ?: return
        val sw = wm()?.currentWindowMetrics?.bounds?.width() ?: 1080
        val width = v.wantedWidth()
        val left = b.centerX() > sw / 2
        val gap = dp(2f)
        p.width = width
        p.height = dp(34f)
        p.x = if (left) b.left - gap - width else b.right + gap
        p.x = p.x.coerceIn(dp(4f), (sw - width - dp(4f)).coerceAtLeast(dp(4f)))
        p.y = b.centerY() - p.height / 2
        v.onLeft = left
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun remove() {
        val v = view ?: return
        view = null; lp = null
        v.stop()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    @SuppressLint("ViewConstructor")
    class PillView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = 12.5f * d
        }
        private var cur = ""
        private var old = ""
        private var swap = 1f          // 0 -> 1 while the new text comes in
        private var alphaK = 0f
        private var anim: ValueAnimator? = null
        private var fade: ValueAnimator? = null
        private var running = true
        private val t0 = SystemClock.uptimeMillis()
        var onLeft = true

        fun wantedWidth(): Int {
            val w = maxOf(tp.measureText(cur), if (swap < 1f) tp.measureText(old) else 0f)
            return (w + px(36f)).toInt()
        }

        fun show(s: String) {
            if (fade?.isRunning == true || alphaK < 1f) fadeTo(1f) {}
            if (s == cur) { invalidate(); return }
            old = cur; cur = s
            anim?.cancel()
            if (old.isEmpty()) { swap = 1f; invalidate(); return }
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 150
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { swap = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        fun fadeOut(done: () -> Unit) = fadeTo(0f, done)

        private fun fadeTo(to: Float, done: () -> Unit) {
            fade?.cancel()
            fade = ValueAnimator.ofFloat(alphaK, to).apply {
                duration = 150
                addUpdateListener { alphaK = it.animatedValue as Float; invalidate() }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    var cancelled = false
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) done() }
                })
                start()
            }
        }

        fun stop() { running = false; anim?.cancel(); fade?.cancel() }

        override fun onDraw(c: Canvas) {
            if (alphaK <= 0.01f) return
            val pack = Theme.current
            val a = alphaK
            // slide 4dp in from the button's side as it appears
            val slide = (1f - a) * px(4f) * (if (onLeft) 1f else -1f)
            c.save(); c.translate(slide, 0f)
            val r = RectF(px(2f), px(4f), width - px(2f), height - px(4f))
            bg.color = 0xFF000000.toInt(); bg.alpha = (40 * a).toInt()
            c.drawRoundRect(RectF(r.left, r.top + px(1.5f), r.right, r.bottom + px(1.5f)), r.height() / 2, r.height() / 2, bg)
            bg.color = pack.pillBg; bg.alpha = (android.graphics.Color.alpha(pack.pillBg) * a).toInt()
            c.drawRoundRect(r, r.height() / 2, r.height() / 2, bg)
            // breathing dot in the AI colour
            val breath = (sin((SystemClock.uptimeMillis() - t0) / 380.0) * 0.5 + 0.5).toFloat()
            bg.color = EdgeGlow.palette(1)[0]; bg.alpha = ((150 + 105 * breath) * a).toInt()
            c.drawCircle(r.left + px(13f), r.centerY(), px(3f) + px(0.8f) * breath, bg)
            val baseY = r.centerY() + tp.textSize * 0.35f
            val tx = r.left + px(23f)
            c.save(); c.clipRect(r.left, r.top, r.right - px(8f), r.bottom)
            tp.color = pack.pillFg
            if (swap < 1f && old.isNotEmpty()) {
                tp.alpha = (255 * a * (1f - swap)).toInt()
                c.drawText(old, tx, baseY - px(6f) * swap, tp)
            }
            tp.alpha = (255 * a * swap).toInt()
            c.drawText(cur, tx, baseY + px(6f) * (1f - swap), tp)
            c.restore()
            c.restore()
            if (running) postInvalidateDelayed(50)
        }
    }
}
