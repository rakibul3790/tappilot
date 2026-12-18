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

    /** Where the round button is on screen (null when hidden). For the activity text beside it. */
    fun bubbleRect(): Rect? = rectOf(bubble, blp)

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
        val size = dp(64f)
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
        ActivityPill.follow()
    }

    private fun hideBubble() {
        val v = bubble ?: return
        v.popOut { if (bubble === v) removeBubble() }
    }

    private fun removeBubble() {
        val v = bubble ?: return
        bubble = null; blp = null
        ActivityPill.follow()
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
        ActivityPill.follow()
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
            dp(204f), v.wantedHeight(),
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
    /** The orb's three inner colours for the current state (running follows the glow colour setting). */
    private fun orbColors(): IntArray = when (AiSession.state) {
        AiSession.State.PAUSED -> intArrayOf(0xFFF5A524.toInt(), 0xFFFFC97A.toInt(), 0xFFE07B39.toInt())
        AiSession.State.USER -> intArrayOf(0xFF34D399.toInt(), 0xFF2EC4B6.toInt(), 0xFFA7F3D0.toInt())
        else -> EdgeGlow.palette(3)
    }
    private fun stateColor(): Int = when (AiSession.state) {
        AiSession.State.PAUSED -> 0xFFF5A524.toInt()
        AiSession.State.USER -> 0xFF34D399.toInt()
        else -> EdgeGlow.palette(1)[0]
    }
    private val INK: Int get() = Theme.current.orbInk

    // =====================================================================
    /**
     * A small living orb: soft colour blobs drift inside a dark glass ball, a thin light orbits it
     * while the AI works, a calm glow breathes around it. Pause slows and warms it, Take control
     * turns it green and still.
     */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class BubbleView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val clip = Path()
        private val t0 = SystemClock.uptimeMillis()
        private var lastFrame = t0
        private var phase = 0f            // drift of the inner blobs; speed follows the state
        private var speed = 1f
        private var orbitLevel = 1f       // the orbiting light, only while the AI works
        private val cur = orbColors().copyOf()
        private var scale = 0f
        private var alphaK = 0f
        private var press = 1f
        private var wiggleAt = 0L
        private var running = true
        private var scaleAnim: ValueAnimator? = null

        // drag
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downRawX = 0f; private var downRawY = 0f
        private var startX = 0; private var startY = 0
        private var dragging = false

        fun popIn() = animScale(0.4f, 1f, 520, OvershootInterpolator(1.5f), true) {}
        fun popOut(done: () -> Unit) = animScale(scale, 0.4f, 240, PathInterpolator(0.4f, 0f, 1f, 1f), false, done)
        fun wiggle() { wiggleAt = SystemClock.uptimeMillis() }
        fun stop() { running = false; scaleAnim?.cancel() }

        private fun animScale(from: Float, to: Float, ms: Long, interp: android.animation.TimeInterpolator, inward: Boolean, done: () -> Unit) {
            scaleAnim?.cancel()
            val a0 = alphaK
            scaleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ms; interpolator = interp
                addUpdateListener {
                    val f = it.animatedValue as Float
                    scale = from + (to - from) * f
                    val lin = it.animatedFraction
                    alphaK = if (inward) (a0 + (1f - a0) * (lin / 0.5f).coerceAtMost(1f)) else a0 * (1f - lin)
                    invalidate()
                }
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
                    press = 0.9f; invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX; val dy = e.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > slop) { dragging = true; closeMenu(); press = 1.08f }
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
            val dt = ((now - lastFrame) / 1000f).coerceIn(0f, 0.1f)
            lastFrame = now
            val t = (now - t0) / 1000f
            val st = AiSession.state
            // ease speed, orbit and colours toward the state, so changes melt instead of jumping
            val wantSpeed = when (st) { AiSession.State.PAUSED -> 0.18f; AiSession.State.USER -> 0.3f; else -> 1f }
            speed += (wantSpeed - speed) * (dt * 4f).coerceAtMost(1f)
            orbitLevel += ((if (st == AiSession.State.RUNNING) 1f else 0f) - orbitLevel) * (dt * 5f).coerceAtMost(1f)
            phase += dt * speed
            val target = orbColors()
            for (i in cur.indices) cur[i] = mix(cur[i], target[i], (dt * 5f).coerceAtMost(1f))

            val cx = width / 2f; val cy = height / 2f
            var s = scale * press
            val wt = (now - wiggleAt) / 1000f
            if (wt in 0f..0.7f) s *= 1f + 0.07f * sin(wt * 26f) * (1f - wt / 0.7f)
            if (s <= 0.01f || alphaK <= 0.01f) { if (running) postInvalidateOnAnimation(); return }
            val breath = (sin(t * 1.9f) + 1f) / 2f
            c.save()
            c.scale(s, s, cx, cy)
            val r = px(20f)
            val ak = alphaK

            // shadow, then a calm aura in the orb's colour
            paint.shader = RadialGradient(cx, cy + px(2.5f), r + px(9f), intArrayOf(withAlpha(Color.BLACK, 0.35f * ak), 0),
                floatArrayOf(0.62f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy + px(2.5f), r + px(9f), paint)
            val auraR = r + px(7f) + px(3f) * breath * speed
            paint.shader = RadialGradient(cx, cy, auraR, intArrayOf(withAlpha(cur[0], 0.42f * ak), withAlpha(cur[1], 0f)),
                floatArrayOf(0.6f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, auraR, paint)

            // glass ball with drifting colour blobs inside
            clip.reset(); clip.addCircle(cx, cy, r, Path.Direction.CW)
            c.save()
            c.clipPath(clip)
            paint.shader = null
            paint.color = withAlpha(INK, ak)
            c.drawCircle(cx, cy, r, paint)
            for (k in 0..2) {
                val a = phase * (1.1f + k * 0.37f) * (if (k == 1) -1f else 1f) + k * 2.1f
                val orbit = r * (0.42f + 0.12f * sin(phase * 0.7f + k))
                val bx = cx + cos(a) * orbit
                val by = cy + sin(a * 0.9f) * orbit
                val br = r * (1.0f + 0.15f * sin(phase * 1.3f + k * 1.7f))
                paint.shader = RadialGradient(bx, by, br, intArrayOf(withAlpha(cur[k], 0.95f * ak), withAlpha(cur[k], 0f)),
                    floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
                c.drawCircle(bx, by, br, paint)
            }
            // soft top-left shine, and a darker lower edge for depth
            paint.shader = RadialGradient(cx - r * 0.38f, cy - r * 0.5f, r * 0.95f,
                intArrayOf(withAlpha(Color.WHITE, Theme.current.orbShine * ak), withAlpha(Color.WHITE, 0f)), null, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r, paint)
            paint.shader = RadialGradient(cx, cy - r * 0.2f, r * 1.25f,
                intArrayOf(0, 0, withAlpha(Color.BLACK, 0.35f * ak)), floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r, paint)
            paint.shader = null
            c.restore()

            // thin rim
            stroke.shader = null
            stroke.strokeWidth = px(1f)
            stroke.color = withAlpha(Color.WHITE, 0.22f * ak)
            c.drawCircle(cx, cy, r - px(0.5f), stroke)

            // orbiting light: a short comet tail around the ball while the AI works
            if (orbitLevel > 0.02f) {
                val ro = r + px(4.5f)
                val sweep = SweepGradient(cx, cy, intArrayOf(0, 0, withAlpha(Color.WHITE, 0.95f * ak * orbitLevel)), floatArrayOf(0f, 0.72f, 1f))
                val m = android.graphics.Matrix(); m.setRotate((t * 230f) % 360f, cx, cy); sweep.setLocalMatrix(m)
                stroke.shader = sweep
                stroke.strokeWidth = px(1.6f)
                c.drawCircle(cx, cy, ro, stroke)
                stroke.shader = null
            }

            // small white sign in the middle
            icon.alpha = (240 * ak).toInt()
            when (st) {
                AiSession.State.PAUSED -> {
                    val w = px(3.2f); val h = px(11f); val gap = px(2.4f)
                    c.drawRoundRect(RectF(cx - gap - w, cy - h / 2, cx - gap, cy + h / 2), w / 2, w / 2, icon)
                    c.drawRoundRect(RectF(cx + gap, cy - h / 2, cx + gap + w, cy + h / 2), w / 2, w / 2, icon)
                }
                AiSession.State.USER -> {
                    val rip = (t * 0.8f) % 1f
                    stroke.strokeWidth = px(1.4f); stroke.color = withAlpha(Color.WHITE, (1f - rip) * 0.9f * ak)
                    c.drawCircle(cx, cy, px(3.5f) + px(7f) * rip, stroke)
                    c.drawCircle(cx, cy, px(3.2f), icon)
                }
                else -> drawSparkle(c, cx, cy, px(7.5f) * (0.9f + 0.12f * breath), t * 18f)
            }
            c.restore()
            if (running) postInvalidateOnAnimation()
        }

        /** Four-point sparkle with soft curved sides. */
        private fun drawSparkle(c: Canvas, cx: Float, cy: Float, r: Float, rot: Float) {
            val p = Path()
            val inner = r * 0.18f
            for (i in 0 until 4) {
                val a = (rot + i * 90f) * (PI / 180f).toFloat()
                val b = (rot + i * 90f + 90f) * (PI / 180f).toFloat()
                val tipX = cx + cos(a) * r; val tipY = cy + sin(a) * r
                val nextX = cx + cos(b) * r; val nextY = cy + sin(b) * r
                val mid = (rot + i * 90f + 45f) * (PI / 180f).toFloat()
                if (i == 0) p.moveTo(tipX, tipY)
                p.quadTo(cx + cos(mid) * inner, cy + sin(mid) * inner, nextX, nextY)
            }
            p.close()
            c.drawPath(p, icon)
        }
    }

    // =====================================================================
    /** Small dark menu that grows out of the orb: a status line, then three plain rows. */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class MenuView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        var growsUp = true
        var anchorX = 0f
        private var prog = 0f
        private var opening = true
        private var anim: ValueAnimator? = null
        private val t0 = SystemClock.uptimeMillis()
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = px(15f); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = px(12.5f) }
        private val ico = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val pad = px(6f)
        private val headH = px(38f)
        private val rowH = px(46f)
        private val divGap = px(9f)
        private var pressed = -1
        private val red = 0xFFFF6B6B.toInt()

        private fun rowTop(i: Int): Float = pad + headH + rowH * i + (if (i == 2) divGap else 0f)

        private fun labels(): List<String> {
            val st = AiSession.state
            return listOf(
                if (st == AiSession.State.PAUSED) "Resume" else "Pause",
                if (st == AiSession.State.USER) "Hand back" else "Take control",
                "Stop",
            )
        }

        private fun status(): String = when (AiSession.state) {
            AiSession.State.PAUSED -> "${AiSession.aiName} is paused"
            AiSession.State.USER -> "You have control"
            else -> "${AiSession.aiName} is working"
        }

        fun wantedHeight(): Int = (pad * 2 + headH + rowH * 3 + divGap).toInt()

        fun open() { opening = true; run(0f, 1f, 420, PathInterpolator(0.16f, 1f, 0.3f, 1f)) {} }
        fun close(done: () -> Unit) { opening = false; run(prog, 0f, 190, PathInterpolator(0.4f, 0f, 1f, 1f), done) }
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
            val p = prog.coerceIn(0f, 1.05f)
            if (p <= 0.001f) return
            val t = (SystemClock.uptimeMillis() - t0) / 1000f
            val pivotY = if (growsUp) height.toFloat() else 0f
            val lift = px(10f) * (1f - p.coerceAtMost(1f)) * (if (growsUp) 1f else -1f)
            c.save()
            c.translate(0f, lift)
            val sc = 0.86f + 0.14f * p
            c.scale(sc, sc, anchorX, pivotY)
            val pa = (p / 0.6f).coerceIn(0f, 1f)

            // panel
            val r = RectF(px(0.5f), px(0.5f), width - px(0.5f), height - px(0.5f))
            bg.shader = null
            bg.color = withAlpha(0xFF141419.toInt(), 0.97f * pa)
            c.drawRoundRect(r, px(22f), px(22f), bg)
            line.strokeWidth = px(1f)
            line.color = withAlpha(Color.WHITE, 0.10f * pa)
            c.drawRoundRect(r, px(22f), px(22f), line)

            // status line with a breathing dot
            val hy = pad + headH / 2f
            val dotA = 0.55f + 0.45f * ((sin(t * 3f) + 1f) / 2f)
            bg.color = withAlpha(stateColor(), pa * dotA)
            c.drawCircle(pad + px(18f), hy, px(3.6f), bg)
            head.color = withAlpha(Color.WHITE, 0.55f * pa)
            c.drawText(ellipsize(status(), width - pad - px(32f) - pad, head), pad + px(32f), hy + px(4.3f), head)

            // rows, each sliding in a moment after the one before
            val names = labels()
            for (i in 0..2) {
                val local = if (opening) ((p - 0.12f - i * 0.07f) / 0.55f).coerceIn(0f, 1f) else pa
                val top = rowTop(i) + px(6f) * (1f - local)
                if (i == 2) {
                    line.color = withAlpha(Color.WHITE, 0.08f * local)
                    c.drawLine(pad + px(14f), top - divGap / 2f, width - pad - px(14f), top - divGap / 2f, line)
                }
                if (i == pressed) {
                    bg.color = withAlpha(Color.WHITE, 0.08f)
                    c.drawRoundRect(RectF(pad, top, width - pad, top + rowH), px(16f), px(16f), bg)
                }
                val cy = top + rowH / 2f
                val col = if (i == 2) red else Color.WHITE
                ico.color = withAlpha(col, 0.92f * local)
                ico.strokeWidth = px(1.8f)
                drawIcon(c, i, pad + px(22f), cy)
                txt.color = withAlpha(col, 0.94f * local)
                c.drawText(names[i], pad + px(44f), cy + px(5.2f), txt)
            }
            c.restore()
            if (opening && prog >= 1f) postInvalidateDelayed(50) // keep the status dot breathing
        }

        private fun ellipsize(s: String, maxW: Float, pt: Paint): String {
            if (pt.measureText(s) <= maxW) return s
            var e = s
            while (e.length > 1 && pt.measureText("$e…") > maxW) e = e.dropLast(1)
            return "$e…"
        }

        /** Thin line icons. */
        private fun drawIcon(c: Canvas, i: Int, x: Float, y: Float) {
            when (i) {
                0 -> if (AiSession.state == AiSession.State.PAUSED) {
                    val p = Path().apply {
                        moveTo(x - px(3.5f), y - px(6f)); lineTo(x + px(5.5f), y); lineTo(x - px(3.5f), y + px(6f)); close()
                    }
                    c.drawPath(p, ico)
                } else {
                    c.drawLine(x - px(3f), y - px(6f), x - px(3f), y + px(6f), ico)
                    c.drawLine(x + px(3f), y - px(6f), x + px(3f), y + px(6f), ico)
                }
                1 -> if (AiSession.state == AiSession.State.USER) {
                    // hand back: a curved arrow
                    c.drawArc(RectF(x - px(6.5f), y - px(5.5f), x + px(6.5f), y + px(7.5f)), 200f, 250f, false, ico)
                    c.drawLine(x - px(6.2f), y - px(2.2f), x - px(7.4f), y - px(7f), ico)
                    c.drawLine(x - px(6.2f), y - px(2.2f), x - px(1.6f), y - px(3.6f), ico)
                } else {
                    // take control: a fingertip with a touch ring
                    c.drawCircle(x, y - px(1f), px(2.4f), ico)
                    c.drawArc(RectF(x - px(7f), y - px(8f), x + px(7f), y + px(6f)), 200f, 140f, false, ico)
                    c.drawLine(x, y + px(1.4f), x, y + px(7f), ico)
                }
                else -> c.drawRoundRect(RectF(x - px(5f), y - px(5f), x + px(5f), y + px(5f)), px(2f), px(2f), ico)
            }
        }

        private fun rowAt(y: Float): Int {
            for (i in 0..2) { val top = rowTop(i); if (y >= top && y < top + rowH) return i }
            return -1
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                // a tap on the orb itself toggles the menu there; anything else closes it
                val b = blp
                val onBubble = b != null && Rect(b.x, b.y, b.x + b.width, b.y + b.height).contains(e.rawX.toInt(), e.rawY.toInt())
                if (!onBubble) closeMenu()
                return true
            }
            val idx = rowAt(e.y)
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

    private fun mix(a: Int, b: Int, f: Float): Int {
        val g = f.coerceIn(0f, 1f)
        fun ch(sh: Int) = (((a shr sh) and 0xFF) + ((((b shr sh) and 0xFF) - ((a shr sh) and 0xFF)) * g)).toInt() and 0xFF
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}
