package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Soft light that rises from all four screen edges while the AI works.
 * It fades away on Pause, Take control and when the task ends. Colour from Settings
 * (Prefs.glowColor: 0 = AI colours that flow around the screen, else one colour).
 * Never takes touches. The window stays for the whole task, so it keeps its place under the round button.
 */
object EdgeGlow {
    /** Colours in Settings. 0 = the AI theme's own colours (they flow around the screen). */
    val COLORS = listOf(0, 0xFF8B5CF6.toInt(), 0xFF3B82F6.toInt(), 0xFF2EC4B6.toInt(),
        0xFFFF7A59.toInt(), 0xFFEC4899.toInt(), 0xFFF5A524.toInt(), 0xFFFFFFFF.toInt())

    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: GlowView? = null

    fun attach(s: PhoneAccessibilityService) { svc = s; update() }
    fun detach() { remove(); svc = null }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    /** Some colours for the orb that match the glow: [n] of them, spread over the palette. */
    fun palette(n: Int, colorSetting: Int = Prefs.glowColor, pack: Theme.Pack = Theme.current): IntArray {
        val ai = pack.glow
        if (colorSetting == 0) return IntArray(n) { ai[(it * 2) % ai.size] }
        return IntArray(n) { i -> if (i % 2 == 0) colorSetting else mix(colorSetting, 0xFFFFFFFF.toInt(), 0.35f) }
    }

    /** Show / fade for the current task state. Any thread. */
    fun update() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { update() }; return }
        val st = AiSession.state
        if (st == AiSession.State.IDLE || ModeManager.mode != Mode.CONTROL) {
            view?.fadeTo(0f) { remove() }
            return
        }
        val on = Prefs.glowOn && st == AiSession.State.RUNNING
        if (on) ensure()?.fadeTo(1f) {} else view?.fadeTo(0f) {}
    }

    fun setHiddenForShot(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    private fun ensure(): GlowView? {
        view?.let { return it }
        val s = svc ?: return null
        val w = wm() ?: return null
        val v = GlowView(s)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot glow"
        }
        try { w.addView(v, p) } catch (e: Exception) { return null }
        view = v
        return v
    }

    private fun remove() {
        val v = view ?: return
        view = null
        v.stop()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    // ---------- drawing (also used by the preview in Settings) ----------
    private val strip = Paint(Paint.ANTI_ALIAS_FLAG)
    private const val STEPS = 12

    /**
     * Draw the glow into [w] x [h]. [depth] is how far the light reaches in, [k] the overall strength 0..1.
     * Corner colours drift around the screen; the light breathes slowly.
     */
    fun draw(c: Canvas, w: Float, h: Float, depth: Float, t: Float, k: Float, colorSetting: Int = Prefs.glowColor,
             pack: Theme.Pack = Theme.current) {
        if (k <= 0.005f) return
        val breath = 0.78f + 0.22f * sin(t * (2f * PI.toFloat() / 3.4f))
        val corner = IntArray(4) { i -> cornerColor(colorSetting, t, i, pack.glow) }
        // top: TL -> TR, right: TR -> BR, bottom: BL -> BR, left: TL -> BL
        edge(c, 0f, 0f, w, 0f, corner[0], corner[1], depth, k * breath) { i, s -> floatArrayOf(0f, i * s, w, (i + 1) * s) }
        edge(c, 0f, 0f, 0f, h, corner[0], corner[3], depth, k * breath) { i, s -> floatArrayOf(i * s, 0f, (i + 1) * s, h) }
        edge(c, w, 0f, w, h, corner[1], corner[2], depth, k * breath) { i, s -> floatArrayOf(w - (i + 1) * s, 0f, w - i * s, h) }
        edge(c, 0f, h, w, h, corner[3], corner[2], depth, k * breath) { i, s -> floatArrayOf(0f, h - (i + 1) * s, w, h - i * s) }
    }

    /** One edge: a colour gradient along it, drawn in thin strips that fade toward the middle of the screen. */
    private inline fun edge(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, a: Int, b: Int,
                            depth: Float, k: Float, rect: (Int, Float) -> FloatArray) {
        strip.shader = LinearGradient(x0, y0, x1, y1, a, b, Shader.TileMode.CLAMP)
        val s = depth / STEPS
        for (i in 0 until STEPS) {
            val f = 1f - i / STEPS.toFloat()
            strip.alpha = (255 * 0.62f * k * f * f).toInt().coerceIn(0, 255)
            val r = rect(i, s)
            c.drawRect(r[0], r[1], r[2], r[3], strip)
        }
        strip.shader = null
    }

    private fun cornerColor(setting: Int, t: Float, i: Int, AI: IntArray): Int {
        if (setting != 0) {
            val f = (sin(t * 0.9f + i * 1.57f) + 1f) / 2f
            return mix(setting, mix(setting, 0xFFFFFFFF.toInt(), 0.4f), f)
        }
        val pos = ((t * 0.07f + i * 0.25f) % 1f) * AI.size
        val a = pos.toInt() % AI.size
        return mix(AI[a], AI[(a + 1) % AI.size], pos - pos.toInt())
    }

    fun mix(a: Int, b: Int, f: Float): Int {
        val g = f.coerceIn(0f, 1f)
        fun ch(sh: Int) = (((a shr sh) and 0xFF) + ((((b shr sh) and 0xFF) - ((a shr sh) and 0xFF)) * g)).toInt() and 0xFF
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    @SuppressLint("ViewConstructor")
    class GlowView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val t0 = SystemClock.uptimeMillis()
        private var level = 0f
        private var target = 0f
        private var anim: ValueAnimator? = null
        private var running = true

        fun fadeTo(to: Float, done: () -> Unit) {
            if (to == target && anim?.isRunning != true && level == to) { done(); return }
            target = to
            anim?.cancel()
            anim = ValueAnimator.ofFloat(level, to).apply {
                duration = if (to > level) 700 else 420
                interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                addUpdateListener { level = it.animatedValue as Float; invalidate() }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    var cancelled = false
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) done() }
                })
                start()
            }
        }

        fun stop() { running = false; anim?.cancel() }

        override fun onDraw(c: Canvas) {
            if (level <= 0.005f) return
            val t = (SystemClock.uptimeMillis() - t0) / 1000f
            draw(c, width.toFloat(), height.toFloat(), 30f * d, t, level)
            // about 30 frames a second is smooth enough for a slow glow and kinder to the battery
            if (running) postInvalidateDelayed(33)
        }
    }
}
