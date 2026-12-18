package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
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
import kotlin.math.hypot

/**
 * The AI's live cursor (Control mode only): stays on screen the whole time Control is on,
 * glides along a soft curve with a fading trail, shows the AI's name and a ripple on each tap.
 * It never takes touches.
 */
object CursorOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: CursorView? = null
    fun attach(s: PhoneAccessibilityService) { svc = s }

    fun detach() {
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

    // ----- look: color and the user's own cursor picture -----
    const val CUSTOM_FILE = "cursor.png"
    @Volatile private var picture: Bitmap? = null
    @Volatile private var pictureLoaded = false

    /** The user's own cursor picture, or null when they use the normal arrow. */
    fun customPicture(ctx: Context): Bitmap? {
        if (!Prefs.customCursor) return null
        if (!pictureLoaded) {
            picture = try { BitmapFactory.decodeFile(java.io.File(ctx.filesDir, CUSTOM_FILE).path) } catch (e: Throwable) { null }
            pictureLoaded = true
        }
        return picture
    }

    /** Settings changed the color or the picture: redraw with the new look. */
    fun lookChanged() {
        pictureLoaded = false
        picture = null
        main.post { view?.invalidate() }
    }

    /** Color for an AI name, following the Settings choice. */
    fun colorFor(ai: String): Int {
        val c = Prefs.cursorColor
        if (c != 0) return c
        val n = ai.lowercase()
        return when {
            n.contains("claude") -> 0xFFD97757.toInt()
            n.contains("gpt") -> 0xFF10A37F.toInt()
            else -> 0xFF2B44D6.toInt()
        }
    }

    /** True for light colors, where white text or a white arrow would be hard to see. */
    fun isLight(c: Int): Boolean =
        (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) > 186

    /**
     * Draws the pointer with its tip at (x, y): the user's picture if they set one,
     * otherwise the arrow (white with a dark edge on Auto, or filled with the chosen color).
     */
    fun drawPointer(c: Canvas, ctx: Context, x: Float, y: Float, scale: Float, alpha: Float, fill: Paint, stroke: Paint, path: Path) {
        val d = ctx.resources.displayMetrics.density
        val pic = customPicture(ctx)
        if (pic != null) {
            val max = 34f * d * scale
            val k = max / maxOf(pic.width, pic.height).toFloat()
            val dst = RectF(x, y, x + pic.width * k, y + pic.height * k)
            fill.color = Color.WHITE; fill.alpha = (255 * alpha).toInt()
            fill.isFilterBitmap = true
            c.drawBitmap(pic, null, dst, fill)
            return
        }
        val s = d * scale
        path.reset()
        path.moveTo(x, y)
        path.lineTo(x + 15 * s, y + 13 * s)
        path.lineTo(x + 8.5f * s, y + 14 * s)
        path.lineTo(x + 12 * s, y + 21.5f * s)
        path.lineTo(x + 8.6f * s, y + 23 * s)
        path.lineTo(x + 5.2f * s, y + 15.6f * s)
        path.lineTo(x, y + 20 * s)
        path.close()
        val chosen = Prefs.cursorColor
        val body = if (chosen == 0) Color.WHITE else chosen
        val edge = if (chosen == 0 || isLight(chosen)) 0xFF16161A.toInt() else Color.WHITE
        fill.color = Color.BLACK; fill.alpha = (60 * alpha).toInt()
        c.save(); c.translate(1f * d, 2f * d); c.drawPath(path, fill); c.restore()
        fill.color = body; fill.alpha = (255 * alpha).toInt()
        c.drawPath(path, fill)
        stroke.color = edge; stroke.alpha = (255 * alpha).toInt(); stroke.strokeWidth = 1.4f * d
        c.drawPath(path, stroke)
    }

    /** Called from the command thread: glide to (x, y) and wait until the cursor arrives. */
    fun glideTo(x: Int, y: Int, ai: String) {
        if (!enabled() || svc == null) return
        val latch = CountDownLatch(1)
        var ms = 0L
        main.post {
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

    /** Show the cursor (at its last spot, or the screen middle the first time). It stays while Control is on. */
    fun present(ai: String) {
        if (!enabled() || svc == null) return
        main.post { ensure()?.present(ai) }
    }

    /** After a command the cursor stays where it is while the task goes on; it hides once the task is finished. */
    fun idle() {
        main.post {
            if (!enabled() || AiSession.state == AiSession.State.IDLE) remove() else view?.settle()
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
            BubbleOverlay.setHiddenForShot(hidden)
            EdgeGlow.setHiddenForShot(hidden)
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
        private var ai = "AI"
        private var alphaK = 0f
        private var press = 0f          // 0..1, pointer squeezes a little on a tap
        private var moving = false
        // comet trail: x, y, time
        private val trail = ArrayList<FloatArray>()
        private val trailMs = 380f
        private var rippleX = 0f
        private var rippleY = 0f
        private var rippleAt = 0L
        private var rippleLong = false
        private var anim: ValueAnimator? = null
        private var fadeIn: ValueAnimator? = null
        private val born = SystemClock.uptimeMillis()

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.BOLD) }
        private val path = Path()

        private fun color(): Int = colorFor(ai)

        private fun screenW() = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
        private fun screenH() = if (height > 0) height.toFloat() else resources.displayMetrics.heightPixels.toFloat()

        private fun appear() {
            if (alphaK >= 0.99f || fadeIn?.isRunning == true) return
            fadeIn = ValueAnimator.ofFloat(alphaK, 1f).apply {
                duration = 260
                addUpdateListener { alphaK = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        fun present(name: String) {
            ai = name
            if (x < 0) { x = screenW() / 2f; y = screenH() / 2f }
            appear()
            invalidate()
        }

        fun settle() { appear(); invalidate() }

        /** Glide along a soft curve, like a hand moving a mouse. Returns how long it takes. */
        fun glide(tx: Float, ty: Float, name: String): Long {
            ai = name
            anim?.cancel()
            if (x < 0) { x = screenW() / 2f; y = screenH() / 2f }
            appear()
            val fx = x
            val fy = y
            val dx = tx - fx
            val dy = ty - fy
            val dist = hypot(dx, dy)
            if (dist < px(2f)) { x = tx; y = ty; invalidate(); return 0 }
            // Control point: off to one side of the straight line, so the path bends.
            val bend = (dist * 0.22f).coerceAtMost(px(140f))
            val side = if (dx >= 0) -1f else 1f
            val cx = (fx + tx) / 2f + (-dy / dist) * bend * side
            val cy = (fy + ty) / 2f + (dx / dist) * bend * side
            val ms = (380 + dist / d * 0.7f).toLong().coerceIn(380, 950)
            moving = true
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ms
                interpolator = PathInterpolator(0.45f, 0f, 0.2f, 1f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    val u = 1f - t
                    x = u * u * fx + 2 * u * t * cx + t * t * tx
                    y = u * u * fy + 2 * u * t * cy + t * t * ty
                    trail.add(floatArrayOf(x, y, SystemClock.uptimeMillis().toFloat()))
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: android.animation.Animator) { moving = false; invalidate() }
                })
            }
            anim?.start()
            return ms
        }

        fun ripple(rx: Float, ry: Float, long: Boolean) {
            rippleX = rx; rippleY = ry; rippleLong = long
            rippleAt = SystemClock.uptimeMillis()
            appear()
            ValueAnimator.ofFloat(0f, 1f, 0f).apply {
                duration = if (long) 700 else 260
                addUpdateListener { press = it.animatedValue as Float; invalidate() }
                start()
            }
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            if (x < 0 || alphaK <= 0.01f) return
            val col = color()
            val a = alphaK
            val now = SystemClock.uptimeMillis()
            // comet trail: thick and bright near the pointer, thin and faded behind it
            val iter = trail.iterator()
            while (iter.hasNext()) if (now - iter.next()[2] > trailMs) iter.remove()
            if (trail.size > 1) {
                stroke.color = col
                for (i in 1 until trail.size) {
                    val p0 = trail[i - 1]
                    val p1 = trail[i]
                    val life = 1f - (now - p1[2]) / trailMs
                    if (life <= 0f) continue
                    stroke.strokeWidth = px(1f) + px(3.5f) * life
                    stroke.alpha = (170 * life * a).toInt()
                    c.drawLine(p0[0], p0[1], p1[0], p1[1], stroke)
                }
            }
            // soft glow that breathes under the tip, so it reads as "live"
            val breath = (kotlin.math.sin((now - born) / 520.0) * 0.5 + 0.5).toFloat()
            fill.color = col
            fill.alpha = ((38 + 34 * breath) * a).toInt()
            c.drawCircle(x, y, px(11f) + px(4f) * breath, fill)
            // ripple
            val k = now - rippleAt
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
            }
            // pointer: tip exactly at (x, y)
            drawPointer(c, context, x, y, 1f - 0.14f * press, a, fill, stroke, path)
            // name tag
            tp.textSize = px(11f)
            val tw = tp.measureText(ai)
            val tx = x + px(18f)
            val ty = y + px(22f)
            val r = RectF(tx, ty, tx + tw + px(16f), ty + px(20f))
            if (r.right > width - px(4f)) r.offset(-(r.right - width + px(4f)) - px(30f), 0f)
            if (r.bottom > height - px(4f)) r.offset(0f, -px(50f))
            fill.color = col; fill.alpha = (255 * a).toInt()
            c.drawRoundRect(r, px(10f), px(10f), fill)
            tp.color = if (isLight(col)) 0xFF16161A.toInt() else Color.WHITE; tp.alpha = (255 * a).toInt()
            c.drawText(ai, r.left + px(8f), r.top + px(14f), tp)
            if (moving || trail.isNotEmpty() || k < dur || press > 0f) postInvalidateOnAnimation()
            else postInvalidateDelayed(40)   // slow breathing while it waits
        }
    }
}
