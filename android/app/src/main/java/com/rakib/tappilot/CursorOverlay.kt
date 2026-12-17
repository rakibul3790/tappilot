package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The AI's visible cursor (Control mode only): glides to the target, shows the AI's name,
 * leaves a dotted trail and a ripple on each tap. It never takes touches.
 */
object CursorOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: CursorView? = null
    private val fade = Runnable { view?.fadeOut() }

    fun attach(s: PhoneAccessibilityService) { svc = s }

    fun detach() {
        main.removeCallbacks(fade)
        remove()
        svc = null
    }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    private fun ensure(): CursorView? {
        view?.let { return it }
        val s = svc ?: return null
        val w = wm() ?: return null
        val v = CursorView(s)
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
            title = "TapPilot cursor"
        }
        try { w.addView(v, p) } catch (e: Exception) { return null }
        view = v
        return v
    }

    private fun remove() {
        val v = view ?: return
        view = null
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    private fun enabled() = ModeManager.mode == Mode.CONTROL && Prefs.showCursor

    /** Called from the command thread: glide to (x, y) and wait until the cursor arrives. */
    fun glideTo(x: Int, y: Int, ai: String) {
        if (!enabled() || svc == null) return
        val latch = CountDownLatch(1)
        var ms = 0L
        main.post {
            main.removeCallbacks(fade)
            val v = ensure()
            if (v == null) { latch.countDown(); return@post }
            ms = v.glide(x.toFloat(), y.toFloat(), ai)
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        if (ms > 0) Thread.sleep(ms + 40)
    }

    /** Ripple where the tap lands. */
    fun tapped(x: Int, y: Int, long: Boolean = false) {
        if (!enabled()) return
        main.post { view?.ripple(x.toFloat(), y.toFloat(), long) }
    }

    fun idle() {
        main.post {
            main.removeCallbacks(fade)
            main.postDelayed(fade, 2500)
        }
    }

    fun hideNow() {
        main.post { remove() }
    }

    /** Hide for a screenshot (blocks briefly), then show again. */
    fun setHiddenForShot(hidden: Boolean) {
        val latch = CountDownLatch(1)
        main.post {
            view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            IslandOverlay.setHiddenForShot(hidden)
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        if (hidden) Thread.sleep(80)
    }

    @SuppressLint("ViewConstructor")
    class CursorView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun px(v: Float) = v * d
        private var x = -1f
        private var y = -1f
        private var fromX = 0f
        private var fromY = 0f
        private var ai = "AI"
        private var alphaK = 0f
        private val trail = ArrayList<FloatArray>()
        private var rippleX = 0f
        private var rippleY = 0f
        private var rippleAt = 0L
        private var rippleLong = false
        private var anim: ValueAnimator? = null

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.BOLD) }
        private val path = Path()

        private fun color(): Int {
            val n = ai.lowercase()
            return when {
                n.contains("claude") -> 0xFFD97757.toInt()
                n.contains("gpt") -> 0xFF10A37F.toInt()
                else -> 0xFF2B44D6.toInt()
            }
        }

        /** Returns how long the glide takes. */
        fun glide(tx: Float, ty: Float, name: String): Long {
            ai = name
            anim?.cancel()
            if (x < 0) {
                // First appearance: start a little below-left of the target.
                x = tx - px(60f); y = ty + px(90f)
            }
            fromX = x; fromY = y
            val dist = hypot(tx - fromX, ty - fromY)
            val ms = (260 + dist / d * 0.6f).toLong().coerceIn(260, 650)
            trail.clear()
            alphaK = 1f
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ms
                interpolator = PathInterpolator(0.3f, 0f, 0.15f, 1f)
                addUpdateListener {
                    val f = it.animatedValue as Float
                    x = fromX + (tx - fromX) * f
                    y = fromY + (ty - fromY) * f
                    if (trail.isEmpty() || hypot(trail.last()[0] - x, trail.last()[1] - y) > px(9f)) trail.add(floatArrayOf(x, y))
                    invalidate()
                }
            }
            anim?.start()
            return ms
        }

        fun ripple(rx: Float, ry: Float, long: Boolean) {
            rippleX = rx; rippleY = ry; rippleLong = long
            rippleAt = SystemClock.uptimeMillis()
            alphaK = 1f
            invalidate()
        }

        fun fadeOut() {
            ValueAnimator.ofFloat(alphaK, 0f).apply {
                duration = 350
                addUpdateListener { alphaK = it.animatedValue as Float; invalidate() }
                start()
            }
            trail.clear()
        }

        override fun onDraw(c: Canvas) {
            if (x < 0 || alphaK <= 0.01f) return
            val col = color()
            val a = alphaK
            // dotted trail
            if (trail.size > 1) {
                stroke.color = col
                stroke.strokeWidth = px(2f)
                stroke.alpha = (150 * a).toInt()
                stroke.pathEffect = DashPathEffect(floatArrayOf(px(2f), px(6f)), 0f)
                path.reset()
                path.moveTo(trail[0][0], trail[0][1])
                for (i in 1 until trail.size) path.lineTo(trail[i][0], trail[i][1])
                c.drawPath(path, stroke)
                stroke.pathEffect = null
            }
            // ripple
            val k = SystemClock.uptimeMillis() - rippleAt
            val dur = if (rippleLong) 900f else 550f
            if (k < dur) {
                val f = k / dur
                stroke.color = col
                stroke.strokeWidth = px(3f) * (1f - f) + px(1f)
                stroke.alpha = (220 * (1f - f) * a).toInt()
                c.drawCircle(rippleX, rippleY, px(10f) + px(26f) * f, stroke)
                fill.color = col
                fill.alpha = (80 * (1f - f) * a).toInt()
                c.drawCircle(rippleX, rippleY, px(10f) * (1f - f * 0.5f), fill)
                postInvalidateOnAnimation()
            }
            // pointer: tip exactly at (x, y)
            val s = px(1f)
            path.reset()
            path.moveTo(x, y)
            path.lineTo(x + 15 * s, y + 13 * s)
            path.lineTo(x + 8.5f * s, y + 14 * s)
            path.lineTo(x + 12 * s, y + 21.5f * s)
            path.lineTo(x + 8.6f * s, y + 23 * s)
            path.lineTo(x + 5.2f * s, y + 15.6f * s)
            path.lineTo(x, y + 20 * s)
            path.close()
            fill.color = Color.BLACK; fill.alpha = (60 * a).toInt()
            c.save(); c.translate(px(1f), px(2f)); c.drawPath(path, fill); c.restore()
            fill.color = Color.WHITE; fill.alpha = (255 * a).toInt()
            c.drawPath(path, fill)
            stroke.color = 0xFF16161A.toInt(); stroke.alpha = (255 * a).toInt(); stroke.strokeWidth = px(1.4f)
            c.drawPath(path, stroke)
            // name tag
            tp.textSize = px(11f)
            val tw = tp.measureText(ai)
            val tx = x + px(18f)
            val ty = y + px(22f)
            val r = RectF(tx, ty, tx + tw + px(16f), ty + px(20f))
            if (r.right > width - px(4f)) r.offset(-(r.right - width + px(4f)) - px(30f), 0f)
            fill.color = col; fill.alpha = (255 * a).toInt()
            c.drawRoundRect(r, px(10f), px(10f), fill)
            tp.color = Color.WHITE; tp.alpha = (255 * a).toInt()
            c.drawText(ai, r.left + px(8f), r.top + px(14f), tp)
            if (anim?.isRunning == true) postInvalidateOnAnimation()
            if (abs(a - 1f) > 0.001f) postInvalidateOnAnimation()
        }
    }
}
