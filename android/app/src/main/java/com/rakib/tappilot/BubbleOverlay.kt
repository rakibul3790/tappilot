package com.rakib.tappilot

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Small round button that floats over the screen while an AI task is on (running, paused or
 * user control). Always gently animated. Drag it anywhere; it settles with a soft spring.
 * Tap it: a menu grows out of it (upwards when there is room) with Pause/Resume,
 * Take control/Hand back and Stop. Hidden when there is no task or the mode is Off.
 * update/wiggle/passThrough may be called from any thread.
 */
object BubbleOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var bubble: BubbleView? = null
    private var blp: WindowManager.LayoutParams? = null
    private var menu: MenuView? = null
    private var mlp: WindowManager.LayoutParams? = null
    private var moveAnim: ValueAnimator? = null
    private val closeMenuLater = Runnable { closeMenu() }

    private val bubbleTarget = object : TouchShield.Target {
        override fun screenRect(): Rect? = rectOf(bubble, blp)
        override fun deliver(e: MotionEvent) { bubble?.dispatchTouchEvent(e) }
    }
    private val menuTarget = object : TouchShield.Target {
        override fun screenRect(): Rect? = rectOf(menu, mlp)
        override fun deliver(e: MotionEvent) { menu?.dispatchTouchEvent(e) }
    }

    private fun rectOf(v: View?, p: WindowManager.LayoutParams?): Rect? {
        if (v == null || p == null || v.visibility != View.VISIBLE) return null
        return Rect(p.x, p.y, p.x + p.width, p.y + p.height)
    }

    fun attach(s: PhoneAccessibilityService) {
        svc = s
        TouchShield.addTarget(menuTarget)
        TouchShield.addTarget(bubbleTarget)
        update()
    }

    fun detach() {
        removeMenu(); removeBubble(); svc = null
    }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)
    private fun dp(v: Float): Int = ((svc?.resources?.displayMetrics?.density ?: 3f) * v).toInt()

    fun update() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { update() }; return }
        if (AiSession.state == AiSession.State.IDLE || ModeManager.mode == Mode.OFF) {
            closeMenu(); hideBubble()
        } else {
            showBubble()
            bubble?.invalidate()
            menu?.invalidate()
        }
    }

    /** Little shake: "use me". */
    fun wiggle() = main.post { bubble?.wiggle() }

    /** During the AI's own gestures the bubble and the menu let touches through. Main thread. */
    fun passMain(on: Boolean) {
        for ((v, p) in listOf(bubble to blp, menu to mlp)) {
            if (v == null || p == null) continue
            p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
        }
    }

    fun setHiddenForShot(hidden: Boolean) {
        val vis = if (hidden) View.INVISIBLE else View.VISIBLE
        bubble?.visibility = vis
        menu?.visibility = vis
    }

    // ---------- bubble window ----------
    private fun screen(): Pair<Int, Int> {
        val b = wm()?.currentWindowMetrics?.bounds ?: return 1080 to 2340
        return b.width() to b.height()
    }

    private fun clampPos(x: Int, y: Int, size: Int): Pair<Int, Int> {
        val (w, h) = screen()
        val m = dp(6f)
        return x.coerceIn(m, w - size - m) to y.coerceIn(dp(70f), h - size - dp(70f))
    }

    private fun showBubble() {
        if (bubble != null) return
        val s = svc ?: return
        val w = wm() ?: return
        val size = dp(76f)
        val (sw, sh) = screen()
        val sx = Prefs.bubbleX.takeIf { it >= 0 } ?: (sw - size - dp(10f))
        val sy = Prefs.bubbleY.takeIf { it >= 0 } ?: (sh * 0.62f).toInt()
        val (x, y) = clampPos(sx, sy, size)
        val v = BubbleView(s)
        val p = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x; this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot bubble"
        }
        try { w.addView(v, p) } catch (e: Exception) { return }
        bubble = v; blp = p
        v.popIn()
    }

    private fun hideBubble() {
        val v = bubble ?: return
        v.popOut { if (bubble === v) removeBubble() }
    }

    private fun removeBubble() {
        val v = bubble ?: return
        bubble = null; blp = null
        moveAnim?.cancel()
        v.stop()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    private fun moveTo(x: Int, y: Int) {
        val v = bubble ?: return
        val p = blp ?: return
        p.x = x; p.y = y
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
        positionMenu()
    }

    /** After a drag: glide into a safe spot with a small spring, then remember it. */
    private fun settle() {
        val p = blp ?: return
        val (tx, ty) = clampPos(p.x, p.y, p.width)
        val fx = p.x; val fy = p.y
        moveAnim?.cancel()
        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                moveTo((fx + (tx - fx) * t).toInt(), (fy + (ty - fy) * t).toInt())
            }
            start()
        }
        Prefs.bubbleX = tx; Prefs.bubbleY = ty
    }

    // ---------- menu window ----------
    private fun toggleMenu() { if (menu != null) closeMenu() else openMenu() }

    private fun openMenu() {
        if (menu != null) return
        val s = svc ?: return
        val w = wm() ?: return
        val v = MenuView(s)
        val p = WindowManager.LayoutParams(
            dp(212f), v.wantedHeight(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot bubble menu"
        }
        menu = v; mlp = p
        positionMenu(add = true)
        try { w.addView(v, p) } catch (e: Exception) { menu = null; mlp = null; return }
        v.open()
        main.removeCallbacks(closeMenuLater)
        main.postDelayed(closeMenuLater, 7000)
    }

    /** Above the bubble when there is room, else below; kept on screen. */
    private fun positionMenu(add: Boolean = false) {
        val v = menu ?: return
        val p = mlp ?: return
        val b = blp ?: return
        val (sw, _) = screen()
        val gap = dp(6f)
        val up = b.y - p.height - gap > dp(60f)
        v.growsUp = up
        p.x = (b.x + b.width / 2 - p.width / 2).coerceIn(dp(8f), sw - p.width - dp(8f))
        p.y = if (up) b.y - p.height - gap else b.y + b.height + gap
        v.anchorX = (b.x + b.width / 2 - p.x).toFloat()
        if (!add) try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun closeMenu() {
        main.removeCallbacks(closeMenuLater)
        val v = menu ?: return
        v.close { if (menu === v) removeMenu() }
    }

    private fun removeMenu() {
        val v = menu ?: return
        menu = null; mlp = null
        v.stop()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    // ---------- colours ----------
    private fun ringColors(): IntArray = when (AiSession.state) {
        AiSession.State.PAUSED -> intArrayOf(0xFFF5A524.toInt(), 0xFFFFD36E.toInt(), 0xFFF5A524.toInt())
        AiSession.State.USER -> intArrayOf(0xFF22C55E.toInt(), 0xFF7DE3A6.toInt(), 0xFF22C55E.toInt())
        else -> intArrayOf(0xFFFF7A59.toInt(), 0xFF8B5CF6.toInt(), 0xFF2EC4B6.toInt(), 0xFFFF7A59.toInt())
    }
    private fun glowColor(): Int = when (AiSession.state) {
        AiSession.State.PAUSED -> 0xFFF5A524.toInt()
        AiSession.State.USER -> 0xFF22C55E.toInt()
        else -> 0xFF8B5CF6.toInt()
    }
    private const val INK = 0xFF16161A.toInt()

    // =====================================================================
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class BubbleView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val t0 = SystemClock.uptimeMillis()
        private var scale = 0f
        private var press = 1f
        private var wiggleAt = 0L
        private var running = true
        private var scaleAnim: ValueAnimator? = null

        // drag
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downRawX = 0f; private var downRawY = 0f
        private var startX = 0; private var startY = 0
        private var dragging = false

        fun popIn() = animScale(0f, 1f, 380, OvershootInterpolator(2f)) {}
        fun popOut(done: () -> Unit) = animScale(scale, 0f, 200, PathInterpolator(0.4f, 0f, 1f, 1f), done)
        fun wiggle() { wiggleAt = SystemClock.uptimeMillis() }
        fun stop() { running = false; scaleAnim?.cancel() }

        private fun animScale(from: Float, to: Float, ms: Long, interp: android.animation.TimeInterpolator, done: () -> Unit) {
            scaleAnim?.cancel()
            scaleAnim = ValueAnimator.ofFloat(from, to).apply {
                duration = ms; interpolator = interp
                addUpdateListener { scale = it.animatedValue as Float; invalidate() }
                addListener(object : AnimatorListenerAdapter() {
                    var cancelled = false
                    override fun onAnimationCancel(animation: Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: Animator) { if (!cancelled) done() }
                })
                start()
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val p = blp ?: return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY
                    startX = p.x; startY = p.y
                    dragging = false
                    moveAnim?.cancel()
                    press = 0.92f; invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX; val dy = e.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > slop) { dragging = true; closeMenu(); press = 1.1f }
                    if (dragging) moveTo(startX + dx.toInt(), startY + dy.toInt())
                }
                MotionEvent.ACTION_UP -> {
                    press = 1f
                    if (dragging) settle() else toggleMenu()
                    dragging = false
                }
                MotionEvent.ACTION_CANCEL -> { press = 1f; if (dragging) settle(); dragging = false }
            }
            return true
        }

        override fun onDraw(c: Canvas) {
            val now = SystemClock.uptimeMillis()
            val t = (now - t0) / 1000f
            val cx = width / 2f; val cy = height / 2f
            var s = scale * press
            val wt = (now - wiggleAt) / 1000f
            if (wt in 0f..0.6f) s *= 1f + 0.08f * sin(wt * 30f) * (1f - wt / 0.6f)
            if (s <= 0.01f) { if (running) postInvalidateOnAnimation(); return }
            c.save()
            c.scale(s, s, cx, cy)
            val r = px(25f)
            val breath = (sin(t * 2.2f) + 1f) / 2f

            // soft glow that breathes
            val gr = r + px(6f) + px(4f) * breath
            paint.shader = RadialGradient(cx, cy, gr, intArrayOf(withAlpha(glowColor(), 0.55f), withAlpha(glowColor(), 0f)),
                floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, gr, paint)
            paint.shader = null

            // dark core
            paint.color = INK
            c.drawCircle(cx, cy, r, paint)

            // turning colour ring
            ring.strokeWidth = px(3f)
            val sweep = SweepGradient(cx, cy, ringColors(), null)
            val m = android.graphics.Matrix(); m.setRotate((t * 120f) % 360f, cx, cy); sweep.setLocalMatrix(m)
            ring.shader = sweep
            c.drawCircle(cx, cy, r - px(1.5f), ring)
            ring.shader = null

            // icon
            when (AiSession.state) {
                AiSession.State.PAUSED -> {
                    val w = px(4.2f); val h = px(14f); val gap = px(3.2f)
                    c.drawRoundRect(RectF(cx - gap - w, cy - h / 2, cx - gap, cy + h / 2), px(1.5f), px(1.5f), icon)
                    c.drawRoundRect(RectF(cx + gap, cy - h / 2, cx + gap + w, cy + h / 2), px(1.5f), px(1.5f), icon)
                }
                AiSession.State.USER -> {
                    // finger touching, with a ripple
                    val rip = (t * 0.9f) % 1f
                    ring.strokeWidth = px(1.6f); ring.color = withAlpha(Color.WHITE, 1f - rip)
                    c.drawCircle(cx, cy - px(3f), px(4f) + px(8f) * rip, ring)
                    c.drawCircle(cx, cy - px(3f), px(4f), icon)
                    c.drawRoundRect(RectF(cx - px(2.4f), cy - px(3f), cx + px(2.4f), cy + px(10f)), px(2.4f), px(2.4f), icon)
                }
                else -> drawSpark(c, cx, cy, px(9f) * (0.9f + 0.12f * breath), t * 40f)
            }
            c.restore()
            if (running) postInvalidateOnAnimation()
        }

        private fun drawSpark(c: Canvas, cx: Float, cy: Float, r: Float, rot: Float) {
            val p = Path()
            for (i in 0 until 8) {
                val a = (rot + i * 45f) * (PI / 180f).toFloat()
                val rr = if (i % 2 == 0) r else r * 0.32f
                val x = cx + cos(a) * rr; val y = cy + sin(a) * rr
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            c.drawPath(p, icon)
            // two small orbiting dots
            for (k in 0..1) {
                val a = (-rot * 3f + k * 180f) * (PI / 180f).toFloat()
                c.drawCircle(cx + cos(a) * r * 1.45f, cy + sin(a) * r * 1.45f, px(1.6f), icon)
            }
        }
    }

    // =====================================================================
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class MenuView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        var growsUp = true
        var anchorX = 0f
        private var prog = 0f
        private var anim: ValueAnimator? = null
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = px(15f); typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3FFFFFF.toInt(); textSize = px(11.5f) }
        private val ico = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rowH = px(54f)
        private val pad = px(8f)
        private var pressed = -1

        private data class Item(val key: String, val title: String, val hint: String, val color: Int)

        private fun items(): List<Item> {
            val st = AiSession.state
            val a = AiSession.aiName
            return listOf(
                if (st == AiSession.State.PAUSED) Item("pause", "Resume", "$a goes on with the task", 0xFF22C55E.toInt())
                else Item("pause", "Pause", "$a waits for a moment", 0xFFF5A524.toInt()),
                if (st == AiSession.State.USER) Item("control", "Hand back", "$a reads the screen and goes on", 0xFF8B5CF6.toInt())
                else Item("control", "Take control", "You use the phone, $a waits", 0xFF2EC4B6.toInt()),
                Item("stop", "Stop", "Turn ${Config.APP_NAME} Off", 0xFFEF4444.toInt()),
            )
        }

        fun wantedHeight(): Int = (pad * 2 + rowH * 3).toInt()

        fun open() = run(0f, 1f, 340, OvershootInterpolator(1.3f)) {}
        fun close(done: () -> Unit) = run(prog, 0f, 170, PathInterpolator(0.4f, 0f, 1f, 1f), done)
        fun stop() { anim?.cancel() }

        private fun run(from: Float, to: Float, ms: Long, i: android.animation.TimeInterpolator, done: () -> Unit) {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(from, to).apply {
                duration = ms; interpolator = i
                addUpdateListener { prog = it.animatedValue as Float; invalidate() }
                addListener(object : AnimatorListenerAdapter() {
                    var cancelled = false
                    override fun onAnimationCancel(animation: Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: Animator) { if (!cancelled) done() }
                })
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val p = prog.coerceAtLeast(0f)
            if (p <= 0.001f) return
            val pivotY = if (growsUp) height.toFloat() else 0f
            c.save()
            c.scale(0.35f + 0.65f * p, 0.15f + 0.85f * p, anchorX, pivotY)
            val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
            bg.color = withAlpha(INK, 0.96f * p.coerceAtMost(1f))
            c.drawRoundRect(r, px(22f), px(22f), bg)
            val list = items()
            for ((i, it) in list.withIndex()) {
                // rows appear one after another
                val local = ((p - i * 0.12f) / 0.64f).coerceIn(0f, 1f)
                val top = pad + rowH * i
                val a = local
                if (i == pressed) {
                    bg.color = withAlpha(Color.WHITE, 0.10f)
                    c.drawRoundRect(RectF(pad, top, width - pad, top + rowH), px(16f), px(16f), bg)
                }
                val cy = top + rowH / 2f
                val ix = pad + px(22f)
                ico.color = withAlpha(it.color, a)
                c.drawCircle(ix, cy, px(13f) * (0.6f + 0.4f * a), ico)
                drawIcon(c, it.key, ix, cy, a)
                txt.alpha = (255 * a).toInt()
                sub.alpha = (180 * a).toInt()
                val tx = ix + px(22f)
                c.drawText(it.title, tx, cy - px(2f), txt)
                c.drawText(ellipsize(it.hint, width - tx - pad), tx, cy + px(14f), sub)
            }
            c.restore()
        }

        private fun ellipsize(s: String, maxW: Float): String {
            if (sub.measureText(s) <= maxW) return s
            var e = s
            while (e.length > 1 && sub.measureText("$e…") > maxW) e = e.dropLast(1)
            return "$e…"
        }

        private fun drawIcon(c: Canvas, key: String, x: Float, y: Float, a: Float) {
            val w = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = withAlpha(Color.WHITE, a) }
            when (key) {
                "pause" -> if (AiSession.state == AiSession.State.PAUSED) {
                    val p = Path().apply { moveTo(x - px(3.5f), y - px(5.5f)); lineTo(x + px(5.5f), y); lineTo(x - px(3.5f), y + px(5.5f)); close() }
                    c.drawPath(p, w)
                } else {
                    c.drawRect(x - px(4.5f), y - px(5f), x - px(1.5f), y + px(5f), w)
                    c.drawRect(x + px(1.5f), y - px(5f), x + px(4.5f), y + px(5f), w)
                }
                "control" -> {
                    c.drawCircle(x, y - px(3f), px(2.8f), w)
                    c.drawRoundRect(RectF(x - px(2f), y - px(3f), x + px(2f), y + px(6f)), px(2f), px(2f), w)
                }
                else -> c.drawRoundRect(RectF(x - px(4.5f), y - px(4.5f), x + px(4.5f), y + px(4.5f)), px(1.5f), px(1.5f), w)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                // a tap on the bubble itself toggles the menu there; anything else closes it
                val b = blp
                val onBubble = b != null && Rect(b.x, b.y, b.x + b.width, b.y + b.height).contains(e.rawX.toInt(), e.rawY.toInt())
                if (!onBubble) closeMenu()
                return true
            }
            val idx = ((e.y - pad) / rowH).toInt().takeIf { e.y >= pad && it in 0..2 } ?: -1
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { pressed = idx; invalidate(); main.removeCallbacks(closeMenuLater) }
                MotionEvent.ACTION_MOVE -> if (idx != pressed) { pressed = -1; invalidate() }
                MotionEvent.ACTION_UP -> {
                    val pick = if (idx == pressed) idx else -1
                    pressed = -1
                    when (pick) {
                        0 -> AiSession.togglePause()
                        1 -> AiSession.toggleControl()
                        2 -> ModeManager.set(Mode.OFF, "bubble")
                    }
                    closeMenu()
                }
                MotionEvent.ACTION_CANCEL -> { pressed = -1; invalidate() }
            }
            return true
        }
    }

    private fun withAlpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
}
