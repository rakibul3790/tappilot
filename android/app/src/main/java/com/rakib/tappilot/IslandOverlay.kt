package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.BlurMaskFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Black "Dynamic Island" built around the front camera hole (centred on it, sized from it).
 * It opens out of the camera (sideways first, then down) and closes back into it. Shows who is working, the current step and the next step.
 * Styles (Settings): 1 Classic, 2 Nudge (small bounce when a task starts), 3 Live (light runs around the edge),
 * 4 Halo (only a glowing ring around the camera until something happens), 5 Glow (soft coloured glow that breathes while working),
 * 6 Wave (a small sound-wave line inside the pill), 7 Shimmer (a light sheen sweeps across the pill).
 * onCommand, onCommandEnd, onDone and passThrough may be called from any thread; the rest on the main thread.
 */
object IslandOverlay {
    enum class State { HIDDEN, SMALL, PEEK, WORKING, APPROVAL, DONE, STOPPED }

    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: IslandView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var camX = 0
    private var camY = 0

    private val collapse = Runnable { if (view?.state in setOf(State.WORKING, State.PEEK, State.DONE)) go(State.SMALL) }
    private val hide = Runnable { if (ModeManager.mode == Mode.OFF) go(State.HIDDEN) }

    /** Island taps keep working when the touch shield is on top of it. */
    private val shieldTarget = object : TouchShield.Target {
        override fun screenRect(): android.graphics.Rect? {
            val v = view ?: return null
            val p = lp ?: return null
            if (v.visibility != View.VISIBLE || v.state == State.HIDDEN) return null
            return android.graphics.Rect(p.x, p.y, p.x + p.width, p.y + p.height)
        }
        override fun deliver(e: MotionEvent) { view?.dispatchTouchEvent(e) }
    }

    fun attach(s: PhoneAccessibilityService) {
        svc = s
        TouchShield.addTarget(shieldTarget)
        onMode()
    }

    fun detach() {
        main.removeCallbacks(collapse); main.removeCallbacks(hide)
        removeWindow()
        svc = null
    }

    private fun dp(v: Float): Float = (svc?.resources?.displayMetrics?.density ?: 3f) * v

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    private var camR = 0

    /** Where the front camera hole is (screen px). Uses the real cutout shape when the phone reports it. */
    private fun findCamera() {
        val w = wm() ?: return
        val m = w.currentWindowMetrics
        val b = m.bounds
        val cut = m.windowInsets.displayCutout
        var found = false
        if (cut != null && b.width() < b.height()) {
            var r: android.graphics.Rect? = null
            try {
                val pth = cut.cutoutPath
                if (pth != null) {
                    val rf = RectF(); pth.computeBounds(rf, true)
                    if (!rf.isEmpty && rf.top < b.height() / 4f) r = android.graphics.Rect(rf.left.toInt(), rf.top.toInt(), rf.right.toInt(), rf.bottom.toInt())
                }
            } catch (e: Throwable) { }
            if (r == null) r = cut.boundingRectTop.takeIf { !it.isEmpty }
            if (r != null) {
                camX = r.centerX(); camY = r.centerY()
                camR = (minOf(r.width(), r.height()) / 2).coerceIn(dp(3f).toInt(), dp(20f).toInt())
                found = true
            }
        }
        if (!found) { camX = b.width() / 2; camY = dp(16f).toInt(); camR = dp(5.5f).toInt() }
    }

    /** For device_status: where the island thinks the camera is. */
    fun cameraInfo(): String = "x=$camX y=$camY r=$camR"

    private fun ensureWindow(): IslandView? {
        view?.let { return it }
        val s = svc ?: return null
        val w = wm() ?: return null
        findCamera()
        val v = IslandView(s)
        v.camLine = camY.toFloat()
        v.camR = camR.toFloat()
        v.onClosed = { if (view === v) removeWindow() }
        val p = WindowManager.LayoutParams(
            10, 10,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot island"
        }
        v.onSizeWanted = { wPx, hPx -> resize(wPx, hPx) }
        try {
            w.addView(v, p)
        } catch (e: Exception) {
            return null
        }
        view = v; lp = p
        return v
    }

    /** The window starts at the top of the screen and is centred on the camera, so the camera sits in the pill's middle. */
    private fun resize(wPx: Int, hPx: Int) {
        val v = view ?: return
        val p = lp ?: return
        p.width = wPx
        p.height = hPx
        p.x = camX - wPx / 2
        p.y = 0
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun removeWindow() {
        val v = view ?: return
        view = null; lp = null
        v.stopAll()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    private fun go(st: State) {
        if (st == State.HIDDEN) {
            // Shrink back into the camera, then go away.
            val v = view ?: return
            if (v.isShown && v.state != State.HIDDEN) v.setState(State.HIDDEN) else removeWindow()
            return
        }
        val v = ensureWindow() ?: return
        v.style = Prefs.islandStyle
        v.setState(st)
    }

    /** Mode changed (or service came up). */
    fun onMode() {
        val mode = ModeManager.mode
        main.removeCallbacks(hide)
        val v = view
        if (mode == Mode.OFF) {
            if (v != null && v.state != State.HIDDEN && v.state != State.STOPPED) {
                v.modeColorFor(Mode.OFF)
                go(State.STOPPED)
                main.postDelayed(hide, 1800)
            } else if (v == null) go(State.HIDDEN)
            return
        }
        val nv = ensureWindow() ?: return
        nv.mode = mode
        if (nv.state == State.HIDDEN || nv.state == State.STOPPED || nv.state == State.SMALL) go(State.SMALL) else nv.invalidate()
    }

    fun styleChanged() {
        view?.let { it.style = Prefs.islandStyle; it.setState(it.state, force = true) }
    }

    /** A command started. [next] may be null. */
    fun onCommand(ai: String, aiControl: Boolean, now: String, next: String?, action: Boolean) {
        main.post { commandMain(ai, aiControl, now, next, action) }
    }

    private fun commandMain(ai: String, aiControl: Boolean, now: String, next: String?, action: Boolean) {
        if (ModeManager.mode == Mode.OFF) return
        val v = ensureWindow() ?: return
        main.removeCallbacks(collapse)
        v.ai = ai
        v.aiControl = aiControl && ModeManager.mode == Mode.CONTROL
        v.now = now
        v.next = next?.takeIf { it.isNotBlank() }
        v.steps++
        v.lastAt = SystemClock.elapsedRealtime()
        if (action || v.state == State.WORKING) {
            go(State.WORKING)
            v.nudge()
        } else if (v.state == State.SMALL || v.state == State.HIDDEN) {
            v.nudge()
        }
    }

    fun onCommandEnd() {
        main.post {
            main.removeCallbacks(collapse)
            main.postDelayed(collapse, Config.ISLAND_IDLE_MS)
        }
    }

    /** An Important action finished well: show "Done" for 2 s. */
    fun onDone(text: String) {
        main.post { doneMain(text) }
    }

    private fun doneMain(text: String) {
        val v = view ?: return
        v.doneText = text
        go(State.DONE)
        main.removeCallbacks(collapse)
        main.postDelayed(collapse, 2200)
    }

    fun onApproval(ai: String, action: String, endsAt: Long) {
        val v = ensureWindow() ?: return
        main.removeCallbacks(collapse)
        v.ai = ai
        v.approvalText = action
        v.approvalEnds = endsAt
        go(State.APPROVAL)
    }

    fun onApprovalEnd() {
        val v = view ?: return
        if (v.state == State.APPROVAL) {
            go(State.WORKING)
            main.removeCallbacks(collapse)
            main.postDelayed(collapse, Config.ISLAND_IDLE_MS)
        }
    }

    /** While the AI's own gesture runs, touches must go through the island to the app below. */
    fun passThrough(on: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) { passMain(on); return }
        val latch = CountDownLatch(1)
        main.post { try { passMain(on) } finally { latch.countDown() } }
        latch.await(500, TimeUnit.MILLISECONDS)
        if (on) Thread.sleep(30)
    }

    private fun passMain(on: Boolean) {
        TouchShield.passMain(on)
        BubbleOverlay.passMain(on)
        val v = view ?: return
        val p = lp ?: return
        p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    /** Hidden for a moment so a screenshot shows the app, not the island. */
    fun setHiddenForShot(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    internal fun userTap(v: IslandView, onStop: Boolean) {
        when {
            onStop -> ModeManager.set(Mode.OFF, "island")
            v.state == State.SMALL -> {
                if (v.now.isEmpty()) v.now = "Ready. No task right now"
                go(State.PEEK)
                main.removeCallbacks(collapse)
                main.postDelayed(collapse, 5000)
            }
            v.state == State.WORKING || v.state == State.PEEK || v.state == State.DONE -> go(State.SMALL)
        }
    }

    // =====================================================================
    @SuppressLint("ViewConstructor")
    class IslandView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun px(v: Float) = v * d

        val padPx = px(12f).toInt()

        /** Camera centre line (view y, = screen y) and hole radius, set by the overlay. */
        var camLine = px(16f)
        var camR = px(5.5f)

        var onSizeWanted: (Int, Int) -> Unit = { _, _ -> }
        var onClosed: () -> Unit = {}
        var state = State.HIDDEN
            private set
        var style = 1
        var mode = Mode.CONTROL
        var ai = "AI"
        var aiControl = true
        var now = ""
        var next: String? = null
        var steps = 0
        var lastAt = 0L
        var doneText = "Done"
        var approvalText = ""
        var approvalEnds = 0L
        private var offColor = false

        // animated pill size (px)
        private var curW = 0f
        private var curH = 0f
        private var fromW = 0f
        private var fromH = 0f
        private var toW = 0f
        private var toH = 0f
        private var contentAlpha = 1f
        private var sizeAnim: ValueAnimator? = null
        private var nudgeStart = 0L
        private val born = SystemClock.uptimeMillis()

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        private val rect = RectF()
        private val path = Path()
        private val sweepMatrix = Matrix()
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
        private val wavePath = Path()
        private val clipPath = Path()
        private var glowRadius = 0f
        private var stopRect = RectF()

        companion object {
            const val GREEN = 0xFF5DC48B.toInt()
            const val COBALT = 0xFF8193FF.toInt()
            const val AMBER = 0xFFE7A949.toInt()
            const val RED = 0xFFF07B6F.toInt()
            const val GREY = 0xFF8E969C.toInt()
            const val DIM = 0xFF5E666C.toInt()
            const val FAINT = 0xFF33393D.toInt()
        }

        fun modeColorFor(m: Mode) { offColor = m == Mode.OFF }

        private fun modeColor(): Int = when {
            offColor || state == State.STOPPED -> RED
            mode == Mode.VIEW || !aiControl && state == State.WORKING -> AMBER
            else -> Theme.current.islandAccent
        }

        private fun maxW(): Float = (resources.displayMetrics.widthPixels - px(24f)).coerceAtMost(px(340f))

        /** Height of the one-line pill: the camera fits inside with an even black ring around it. */
        private fun h0(): Float = maxOf(camR * 2 + px(16f), px(30f))
        private fun camGap(): Float = camR + px(9f)

        /** Pill top for a given height: centred on the camera while one line, then it grows downward. */
        private fun topFor(h: Float): Float = camLine - minOf(h, h0()) / 2f
        private fun bottomFor(h: Float): Float = topFor(h) + h

        private fun target(st: State): Pair<Float, Float> {
            val half = h0() / 2f
            return when (st) {
                State.HIDDEN -> camR * 2 to camR * 2
                State.SMALL -> if (style == 4) (camR * 2 + px(3f)) to (camR * 2 + px(3f)) else px(176f) to h0()
                State.PEEK -> maxW() to half + px(61f)
                State.WORKING -> maxW() to (if (next != null) half + px(84f) else half + px(61f))
                State.APPROVAL -> maxW() to half + px(61f)
                State.DONE, State.STOPPED -> (maxW() - px(60f)) to h0()
            }
        }

        fun setState(st: State, force: Boolean = false) {
            if (st == state && !force) {
                // size may change (next step appeared)
                val (w, h) = target(st)
                if (w != toW || h != toH) animateTo(w, h, fade = false)
                invalidate()
                return
            }
            offColor = offColor && st == State.STOPPED
            val wasHidden = state == State.HIDDEN
            state = st
            val (w, h) = target(st)
            if (curW == 0f || wasHidden && sizeAnim?.isRunning != true) {
                // Start as the camera itself.
                curW = camR * 2; curH = camR * 2
            }
            animateTo(w, h, fade = st != State.HIDDEN)
            invalidate()
        }

        private fun easeOut(t: Float): Float { val u = 1f - t; return 1f - u * u * u }
        private fun easeInOut(t: Float): Float = if (t < 0.5f) 4f * t * t * t else 1f - (-2f * t + 2f).let { it * it * it } / 2f
        private fun back(t: Float): Float { val c1 = 1.15f; val c3 = c1 + 1f; val u = t - 1f; return 1f + c3 * u * u * u + c1 * u * u }

        /**
         * Opening: the pill first spreads sideways out of the camera, then drops down.
         * Closing: it pulls up first, then slides sideways back into the camera.
         */
        private fun animateTo(w: Float, h: Float, fade: Boolean) {
            sizeAnim?.cancel()
            fromW = curW; fromH = curH; toW = w; toH = h
            val opening = toW * toH >= fromW * fromH
            val heightFirst = !opening && fromH > h0() + 1f
            // Window first grows to the bigger size; it shrinks only after the animation.
            val winW = (maxOf(fromW, toW) + padPx * 2).toInt()
            val winH = (maxOf(bottomFor(fromH), bottomFor(toH)) + padPx).toInt()
            onSizeWanted(winW, winH)
            var cancelled = false
            val a = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (opening) 560 else 440
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    val p1 = (f / 0.62f).coerceIn(0f, 1f)
                    val p2 = ((f - 0.30f) / 0.70f).coerceIn(0f, 1f)
                    val wF: Float
                    val hF: Float
                    if (opening) { wF = back(p1); hF = easeOut(p2) }
                    else if (heightFirst) { hF = easeInOut(p1); wF = easeInOut(p2) }
                    else { wF = easeInOut(p1); hF = easeInOut(p2) }
                    curW = fromW + (toW - fromW) * wF
                    curH = fromH + (toH - fromH) * hF
                    contentAlpha = if (fade) ((f - 0.55f) / 0.45f).coerceIn(0f, 1f) else 1f
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (cancelled) return
                        curW = toW; curH = toH; contentAlpha = 1f
                        if (state == State.HIDDEN) { onClosed(); return }
                        onSizeWanted((toW + padPx * 2).toInt(), (bottomFor(toH) + padPx).toInt())
                        invalidate()
                    }
                })
            }
            sizeAnim = a
            a.start()
        }

        fun nudge() {
            if (style == 2 || style == 7) { nudgeStart = SystemClock.uptimeMillis(); invalidate() }
        }

        fun stopAll() { sizeAnim?.cancel() }

        private fun animating(): Boolean {
            val t = SystemClock.uptimeMillis()
            return sizeAnim?.isRunning == true ||
                state == State.WORKING || state == State.APPROVAL ||
                (style == 2 && t - nudgeStart < 600) ||
                (style == 7 && t - nudgeStart < 1000) ||
                style == 3 || (style == 4 && state == State.SMALL)
        }

        private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, maxW: Float, alpha: Float,
                         align: Paint.Align = Paint.Align.LEFT, spacing: Float = 0f) {
            if (maxW <= px(6f)) return
            tp.textSize = px(size)
            tp.color = color
            tp.alpha = (Color.alpha(color) * alpha).toInt()
            tp.typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            tp.letterSpacing = spacing
            tp.textAlign = align
            val shown = TextUtils.ellipsize(s, tp, maxW, TextUtils.TruncateAt.END).toString()
            c.drawText(shown, x, y, tp)
        }

        /** Baseline that puts text of [size] sp vertically centred on line [y]. */
        private fun mid(y: Float, size: Float): Float = y + px(size) * 0.36f

        private fun circle(c: Canvas, x: Float, y: Float, r: Float, color: Int, alpha: Float = 1f) {
            fill.color = color
            fill.alpha = (Color.alpha(color) * alpha).toInt()
            c.drawCircle(x, y, r, fill)
        }

        override fun onDraw(c: Canvas) {
            if (state == State.HIDDEN && sizeAnim?.isRunning != true) return
            val t = SystemClock.uptimeMillis()
            val cx = width / 2f
            val top = topFor(curH)
            var sx = 1f
            if (style == 2) {
                val k = (t - nudgeStart).toFloat()
                if (k in 0f..600f) sx = 1f + 0.07f * sin(k / 600f * PI.toFloat()) * (1f - k / 600f) * 2f
            }
            c.save()
            c.scale(sx, 1f + (sx - 1f) * 0.6f, cx, camLine)

            val left = cx - curW / 2
            rect.set(left, top, left + curW, top + curH)
            val radius = minOf(curH / 2, curW / 2, px(28f))

            val haloSmall = style == 4 && state == State.SMALL && sizeAnim?.isRunning != true
            if (haloSmall) {
                // Only a breathing ring around the camera.
                val breath = (sin((t - born) / 900.0 * PI) * 0.5 + 0.5).toFloat()
                stroke.color = modeColor()
                stroke.strokeWidth = px(2.2f)
                stroke.alpha = (110 + 145 * breath).toInt()
                c.drawCircle(cx, camLine, camR + px(4.5f) + px(1.2f) * breath, stroke)
                circle(c, cx, camLine, camR + px(1.5f), Color.BLACK)
                c.restore()
                postInvalidateOnAnimation()
                return
            }

            if (style == 5 && state != State.HIDDEN) drawGlow(c, rect, radius, t)

            // soft shadow under big states
            if (style != 5 && curH > h0() + px(10f)) {
                shadow.alpha = 70
                c.drawRoundRect(RectF(rect.left + px(4f), rect.top + px(6f), rect.right - px(4f), rect.bottom + px(6f)), radius, radius, shadow)
            }
            fill.color = Color.BLACK
            fill.alpha = 255
            c.drawRoundRect(rect, radius, radius, fill)

            if (style == 3 && state != State.HIDDEN) {
                // light running around the edge, the island itself never moves
                val ang = ((t - born) % 2600L) / 2600f * 360f
                val col = modeColor()
                val sg = SweepGradient(cx, top + curH / 2,
                    intArrayOf(0x00000000, col and 0x00FFFFFF, col, col and 0x00FFFFFF, 0x00000000),
                    floatArrayOf(0f, 0.08f, 0.14f, 0.20f, 1f))
                sweepMatrix.setRotate(ang, cx, top + curH / 2)
                sg.setLocalMatrix(sweepMatrix)
                stroke.shader = sg
                stroke.strokeWidth = px(1.6f)
                stroke.alpha = 255
                val inset = px(0.8f)
                c.drawRoundRect(RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset), radius, radius, stroke)
                stroke.shader = null
            }

            if (style == 6 && state != State.HIDDEN) drawWave(c, rect, cx, t)
            if (style == 7 && state != State.HIDDEN) drawSheen(c, rect, radius, t)

            // The real camera shows through the black pill, so nothing is drawn for it.
            val a = contentAlpha
            when (state) {
                State.SMALL -> drawSmall(c, cx, left, a)
                State.WORKING, State.PEEK -> drawWorking(c, cx, left, top, a, t)
                State.APPROVAL -> drawApproval(c, cx, left, top, a, t)
                State.DONE -> drawLine(c, cx, left, a, GREEN, "check", doneText, ai)
                State.STOPPED -> drawLine(c, cx, left, a, RED, "power", "Control stopped", "by you")
                else -> Unit
            }
            c.restore()
            if (animating()) postInvalidateOnAnimation()
        }

        private fun busy(): Boolean = state == State.WORKING || state == State.APPROVAL

        /** Style 5: soft glow in the mode colour around the pill; it breathes while the AI works. */
        private fun drawGlow(c: Canvas, r: RectF, radius: Float, t: Long) {
            val breath = if (busy()) (sin((t - born) / 1100.0 * PI) * 0.5 + 0.5).toFloat() else 0.35f
            val blur = px(7f) + px(5f) * breath
            if (glowRadius != blur) { glow.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL); glowRadius = blur }
            glow.color = modeColor()
            glow.alpha = (70 + 110 * breath).toInt()
            val g = px(1.5f) + px(2f) * breath
            c.drawRoundRect(RectF(r.left - g, r.top - g, r.right + g, r.bottom + g), radius + g, radius + g, glow)
        }

        /** Style 6: a thin sound-wave line along the bottom of the pill; it moves while the AI works. */
        private fun drawWave(c: Canvas, r: RectF, cx: Float, t: Long) {
            val working = busy()
            val small = curH <= h0() + 1f
            val y = r.bottom - (if (small) px(3.6f) else px(6f))
            val half = if (small) minOf(r.width() * 0.22f, px(34f)) else r.width() / 2f - px(26f)
            if (half < px(8f)) return
            val amp = if (working) px(2.4f) else px(1f)
            val phase = if (working) (t - born) / 180f else 0f
            wavePath.reset()
            var x = -half
            var first = true
            while (x <= half) {
                val fade = 1f - (abs(x) / half).let { it * it }
                val yy = y - amp * fade * sin(x / px(5f) - phase)
                if (first) { wavePath.moveTo(cx + x, yy); first = false } else wavePath.lineTo(cx + x, yy)
                x += px(1.5f)
            }
            wave.color = modeColor()
            wave.strokeWidth = px(1.4f)
            wave.alpha = if (working) 230 else 120
            c.drawPath(wavePath, wave)
        }

        /** Style 7: a light sheen sweeps across the pill when a task starts and while the AI works. */
        private fun drawSheen(c: Canvas, r: RectF, radius: Float, t: Long) {
            val sinceNudge = t - nudgeStart
            val f = when {
                sinceNudge in 0..999 -> sinceNudge / 1000f
                busy() -> ((t - born) % 2600L) / 1600f
                else -> return
            }
            if (f > 1f) return
            val band = maxOf(r.height() * 1.4f, px(40f))
            val x = r.left - band + (r.width() + band * 2) * f
            sheen.shader = LinearGradient(x - band / 2, r.top, x + band / 2, r.bottom,
                intArrayOf(0x00FFFFFF, 0x30FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            clipPath.reset()
            clipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
            c.save()
            c.clipPath(clipPath)
            c.drawRect(r, sheen)
            c.restore()
            sheen.shader = null
        }

        /** One line: dot and name on the left of the camera, icon on the right. */
        private fun drawSmall(c: Canvas, cx: Float, left: Float, a: Float) {
            if (curW < px(120f) || a <= 0.01f) return
            val col = modeColor()
            val y = camLine
            circle(c, left + px(16f), y, px(7f), col, 0.25f * a)
            circle(c, left + px(16f), y, px(3.8f), col, a)
            val label = if (mode == Mode.VIEW) "View" else if (lastAt > 0 && SystemClock.elapsedRealtime() - lastAt < 120_000) ai else "Control"
            text(c, label, left + px(26f), mid(y, 10.5f), 10.5f, Color.WHITE, true, cx - camGap() - (left + px(26f)), a)
            drawIcon(c, if (mode == Mode.VIEW) "eye" else "pointer", left + curW - px(18f), y, px(7f), col, a)
        }

        private fun avatarColor(name: String): Int {
            val n = name.lowercase()
            return when {
                n.contains("claude") -> 0xFFD97757.toInt()
                n.contains("gpt") || n.contains("openai") -> 0xFF10A37F.toInt()
                n.contains("gemini") -> 0xFF4C8DF6.toInt()
                n.contains("muse") -> 0xFFB46CD9.toInt()
                else -> intArrayOf(0xFF6C8EBF.toInt(), 0xFFC9874A.toInt(), 0xFF7FA36B.toInt(), 0xFFB0708A.toInt())[abs(name.hashCode()) % 4]
            }
        }

        /** Top row sits on the camera line (name left, mode right); the step goes underneath. */
        private fun drawWorking(c: Canvas, cx: Float, left: Float, top: Float, a: Float, t: Long) {
            if (a <= 0.01f) return
            val w = curW
            val right = left + w
            val col = modeColor()
            // top row, either side of the camera
            circle(c, left + px(20f), camLine, px(3.6f), col, a)
            text(c, ai, left + px(30f), mid(camLine, 11.5f), 11.5f, Color.WHITE, true, cx - camGap() - (left + px(30f)), a)
            val modeWord = if (mode == Mode.VIEW || !aiControl) "View only" else "Control"
            text(c, modeWord, right - px(18f), mid(camLine, 10.5f), 10.5f, GREY, false, right - px(18f) - (cx + camGap()), a, Paint.Align.RIGHT)
            // step row
            val row = camLine + px(34f)
            val ax = left + px(30f)
            circle(c, ax, row, px(14f), avatarColor(ai), a)
            text(c, ai.take(1).uppercase(), ax, row + px(5f), 13f, Color.WHITE, true, px(28f), a, Paint.Align.CENTER)
            val working = state == State.WORKING
            stroke.color = col
            stroke.strokeWidth = px(2f)
            stroke.alpha = (255 * a).toInt()
            if (working) {
                val ang = ((t - born) % 2400L) / 2400f * 360f
                c.save(); c.rotate(ang, ax, row)
                stroke.pathEffect = DashPathEffect(floatArrayOf(px(36f), px(24f)), 0f)
                c.drawCircle(ax, row, px(17.5f), stroke)
                stroke.pathEffect = null
                c.restore()
            } else {
                stroke.alpha = (90 * a).toInt()
                c.drawCircle(ax, row, px(17.5f), stroke)
            }
            text(c, now.ifEmpty { "Working" }, left + px(56f), mid(row, 13.5f), 13.5f, Color.WHITE, false, w - px(124f), a)
            // Stop button
            stopRect = RectF(right - px(56f), row - px(14f), right - px(16f), row + px(14f))
            fill.color = 0xFF2A1513.toInt(); fill.alpha = (255 * a).toInt()
            c.drawRoundRect(stopRect, px(14f), px(14f), fill)
            fill.color = RED; fill.alpha = (255 * a).toInt()
            val s = px(5f)
            c.drawRoundRect(RectF(stopRect.centerX() - s, stopRect.centerY() - s, stopRect.centerX() + s, stopRect.centerY() + s), px(1.5f), px(1.5f), fill)
            if (next != null && curH > h0() / 2f + px(72f)) {
                val ly = camLine + px(58f)
                fill.color = 0xFF1E2326.toInt(); fill.alpha = (255 * a).toInt()
                c.drawRect(left + px(18f), ly, right - px(18f), ly + px(1f), fill)
                val ny = ly + px(14f)
                text(c, "NEXT", left + px(18f), mid(ny, 9f), 9f, DIM, true, px(40f), a, spacing = 0.08f)
                text(c, next ?: "", left + px(52f), mid(ny, 11f), 11f, 0xFFC9CFD3.toInt(), false, w - px(140f), a)
                // moving dashes
                val k = ((t - born) / 260L % 4).toInt()
                for (i in 0 until 4) {
                    val on = working && i == k
                    fill.color = if (on) col else FAINT
                    fill.alpha = (255 * a).toInt()
                    val x = right - px(74f) + i * px(14f)
                    c.drawRoundRect(RectF(x, ny - px(2.5f), x + px(10f), ny + px(2.5f)), px(2.5f), px(2.5f), fill)
                }
            }
        }

        private fun drawApproval(c: Canvas, cx: Float, left: Float, top: Float, a: Float, t: Long) {
            if (a <= 0.01f) return
            val w = curW
            val right = left + w
            text(c, "Needs your OK", left + px(20f), mid(camLine, 11.5f), 11.5f, AMBER, true, cx - camGap() - (left + px(20f)), a)
            val left2 = ((approvalEnds - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
            text(c, "0:%02d".format(left2), right - px(18f), mid(camLine, 11f), 11f, GREY, true, px(50f), a, Paint.Align.RIGHT)
            val row = camLine + px(34f)
            val ax = left + px(30f)
            val pulse = (sin((t - born) / 500.0 * PI) * 0.5 + 0.5).toFloat()
            circle(c, ax, row, px(14f) + px(2f) * pulse, 0xFF3A2C14.toInt(), a)
            drawIcon(c, "alert", ax, row, px(7f), AMBER, a)
            text(c, "$ai wants to ${approvalText.replaceFirstChar { it.lowercase() }}", left + px(56f), mid(row, 12.5f), 12.5f, Color.WHITE, false, w - px(76f), a)
        }

        /** One line around the camera: icon and words on the left, a short note on the right. */
        private fun drawLine(c: Canvas, cx: Float, left: Float, a: Float, col: Int, icon: String, main: String, side: String) {
            if (a <= 0.01f) return
            val w = curW
            val y = camLine
            val ix = left + px(20f)
            circle(c, ix, y, px(9.5f), (col and 0x00FFFFFF) or 0x33000000, a)
            drawIcon(c, icon, ix, y, px(5.5f), col, a)
            text(c, main, left + px(36f), mid(y, 11.5f), 11.5f, Color.WHITE, true, cx - camGap() - (left + px(36f)), a)
            text(c, side, left + w - px(16f), mid(y, 10.5f), 10.5f, GREY, false, (left + w - px(16f)) - (cx + camGap()), a, Paint.Align.RIGHT)
        }

        /** Tiny line icons drawn in code. */
        private fun drawIcon(c: Canvas, name: String, x: Float, y: Float, r: Float, color: Int, a: Float) {
            stroke.color = color
            stroke.alpha = (255 * a).toInt()
            stroke.strokeWidth = px(1.7f)
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.strokeJoin = Paint.Join.ROUND
            path.reset()
            when (name) {
                "pointer" -> {
                    path.moveTo(x - r * 0.7f, y - r)
                    path.lineTo(x + r * 0.8f, y + r * 0.1f)
                    path.lineTo(x + r * 0.05f, y + r * 0.3f)
                    path.lineTo(x - r * 0.3f, y + r)
                    path.close()
                    c.drawPath(path, stroke)
                }
                "eye" -> {
                    c.drawOval(RectF(x - r, y - r * 0.6f, x + r, y + r * 0.6f), stroke)
                    c.drawCircle(x, y, r * 0.28f, stroke)
                }
                "check" -> {
                    path.moveTo(x - r * 0.8f, y); path.lineTo(x - r * 0.2f, y + r * 0.6f); path.lineTo(x + r * 0.9f, y - r * 0.6f)
                    c.drawPath(path, stroke)
                }
                "power" -> {
                    c.drawArc(RectF(x - r, y - r, x + r, y + r), -60f, 300f, false, stroke)
                    c.drawLine(x, y - r * 1.1f, x, y - r * 0.1f, stroke)
                }
                "alert" -> {
                    c.drawLine(x, y - r * 0.8f, x, y + r * 0.2f, stroke)
                    c.drawPoint(x, y + r * 0.8f, stroke)
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action == MotionEvent.ACTION_UP) {
                val onStop = (state == State.WORKING || state == State.PEEK) && stopRect.contains(e.x, e.y)
                if (state != State.APPROVAL) IslandOverlay.userTap(this, onStop)
            }
            return true
        }
    }
}
