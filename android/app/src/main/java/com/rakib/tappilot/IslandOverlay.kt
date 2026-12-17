package com.rakib.tappilot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Black "Dynamic Island" around the front camera. Shows who is working, the current step and the next step.
 * Styles (Settings): 1 Classic, 2 Nudge (small bounce when a task starts), 3 Live (light runs around the edge),
 * 4 Halo (only a glowing ring around the camera until something happens).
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

    fun attach(s: PhoneAccessibilityService) {
        svc = s
        onMode()
    }

    fun detach() {
        main.removeCallbacks(collapse); main.removeCallbacks(hide)
        removeWindow()
        svc = null
    }

    private fun dp(v: Float): Float = (svc?.resources?.displayMetrics?.density ?: 3f) * v

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    private fun findCamera() {
        val w = wm() ?: return
        val m = w.currentWindowMetrics
        val b = m.bounds
        val cut = m.windowInsets.displayCutout
        val r = cut?.boundingRectTop
        if (r != null && !r.isEmpty && b.width() < b.height()) {
            camX = r.centerX(); camY = r.centerY()
        } else {
            camX = b.width() / 2; camY = dp(18f).toInt()
        }
    }

    private fun ensureWindow(): IslandView? {
        view?.let { return it }
        val s = svc ?: return null
        val w = wm() ?: return null
        findCamera()
        val v = IslandView(s)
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

    private fun resize(wPx: Int, hPx: Int) {
        val v = view ?: return
        val p = lp ?: return
        val pad = v.padPx
        p.width = wPx
        p.height = hPx
        p.x = camX - wPx / 2
        p.y = (camY - v.camOffsetPx - pad).coerceAtLeast(0)
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun removeWindow() {
        val v = view ?: return
        view = null; lp = null
        v.stopAll()
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    private fun go(st: State) {
        if (st == State.HIDDEN) { removeWindow(); return }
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
        val camOffsetPx = px(15f).toInt()

        var onSizeWanted: (Int, Int) -> Unit = { _, _ -> }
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
            else -> COBALT
        }

        private fun maxW(): Float = (resources.displayMetrics.widthPixels - px(24f)).coerceAtMost(px(340f))

        private fun target(st: State): Pair<Float, Float> = when (st) {
            State.HIDDEN -> 0f to 0f
            State.SMALL -> if (style == 4) px(34f) to px(30f) else px(156f) to px(30f)
            State.PEEK -> maxW() to px(76f)
            State.WORKING -> maxW() to (if (next != null) px(98f) else px(76f))
            State.APPROVAL -> maxW() to px(76f)
            State.DONE, State.STOPPED -> (maxW() - px(80f)) to px(58f)
        }

        fun setState(st: State, force: Boolean = false) {
            if (st == state && !force) {
                // size may change (next step appeared)
                val (w, h) = target(st)
                if (w != toW || h != toH) animateTo(w, h, grow = h > curH)
                invalidate()
                return
            }
            val wasSmall = state == State.SMALL || state == State.HIDDEN
            offColor = offColor && st == State.STOPPED
            state = st
            val (w, h) = target(st)
            if (curW == 0f) { curW = px(30f); curH = px(30f) }
            animateTo(w, h, grow = w * h >= curW * curH)
            if (wasSmall && st != State.SMALL) contentAlpha = 0f
            invalidate()
        }

        private fun animateTo(w: Float, h: Float, grow: Boolean) {
            sizeAnim?.cancel()
            fromW = curW; fromH = curH; toW = w; toH = h
            // Window first grows to the bigger size; it shrinks only after the animation.
            val winW = (maxOf(fromW, toW) + padPx * 2).toInt()
            val winH = (maxOf(fromH, toH) + padPx * 2).toInt()
            onSizeWanted(winW, winH)
            val a = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (grow) 420 else 300
                interpolator = if (grow) OvershootInterpolator(1.05f) else DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    curW = fromW + (toW - fromW) * f
                    curH = fromH + (toH - fromH) * f
                    contentAlpha = if (grow) ((f - 0.45f) / 0.55f).coerceIn(0f, 1f) else 1f
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        curW = toW; curH = toH; contentAlpha = 1f
                        onSizeWanted((toW + padPx * 2).toInt(), (toH + padPx * 2).toInt())
                        invalidate()
                    }
                })
            }
            sizeAnim = a
            a.start()
        }

        fun nudge() {
            if (style == 2) { nudgeStart = SystemClock.uptimeMillis(); invalidate() }
        }

        fun stopAll() { sizeAnim?.cancel() }

        private fun animating(): Boolean {
            val t = SystemClock.uptimeMillis()
            return sizeAnim?.isRunning == true ||
                state == State.WORKING || state == State.APPROVAL ||
                (style == 2 && t - nudgeStart < 600) ||
                style == 3 || (style == 4 && state == State.SMALL)
        }

        private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, maxW: Float, alpha: Float,
                         align: Paint.Align = Paint.Align.LEFT, spacing: Float = 0f) {
            tp.textSize = px(size)
            tp.color = color
            tp.alpha = (Color.alpha(color) * alpha).toInt()
            tp.typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            tp.letterSpacing = spacing
            tp.textAlign = align
            val shown = TextUtils.ellipsize(s, tp, maxW, TextUtils.TruncateAt.END).toString()
            c.drawText(shown, x, y, tp)
        }

        private fun circle(c: Canvas, x: Float, y: Float, r: Float, color: Int, alpha: Float = 1f) {
            fill.color = color
            fill.alpha = (Color.alpha(color) * alpha).toInt()
            c.drawCircle(x, y, r, fill)
        }

        override fun onDraw(c: Canvas) {
            if (state == State.HIDDEN) return
            val t = SystemClock.uptimeMillis()
            val cx = width / 2f
            val top = padPx.toFloat()
            var sx = 1f
            if (style == 2) {
                val k = (t - nudgeStart).toFloat()
                if (k in 0f..600f) sx = 1f + 0.07f * sin(k / 600f * PI.toFloat()) * (1f - k / 600f) * 2f
            }
            c.save()
            c.scale(sx, 1f + (sx - 1f) * 0.6f, cx, top + curH / 2)

            val left = cx - curW / 2
            rect.set(left, top, left + curW, top + curH)
            val radius = minOf(curH / 2, px(30f))

            val haloSmall = style == 4 && state == State.SMALL && sizeAnim?.isRunning != true
            if (haloSmall) {
                // Only a breathing ring around the camera.
                val breath = (sin((t - born) / 900.0 * PI) * 0.5 + 0.5).toFloat()
                stroke.color = modeColor()
                stroke.strokeWidth = px(2.2f)
                stroke.alpha = (110 + 145 * breath).toInt()
                c.drawCircle(cx, top + px(15f), px(10.5f) + px(1.2f) * breath, stroke)
                circle(c, cx, top + px(15f), px(7.5f), Color.BLACK)
                c.restore()
                postInvalidateOnAnimation()
                return
            }

            // soft shadow under big states
            if (curH > px(40f)) {
                shadow.alpha = 70
                c.drawRoundRect(RectF(rect.left + px(4f), rect.top + px(6f), rect.right - px(4f), rect.bottom + px(6f)), radius, radius, shadow)
            }
            fill.color = Color.BLACK
            fill.alpha = 255
            c.drawRoundRect(rect, radius, radius, fill)

            if (style == 3) {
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

            // camera hole stays black on top
            circle(c, cx, top + px(15f), px(6.5f), 0xFF111111.toInt())
            circle(c, cx, top + px(15f), px(3f), 0xFF1D2B33.toInt())

            val a = contentAlpha
            when (state) {
                State.SMALL -> drawSmall(c, left, top, a)
                State.WORKING, State.PEEK -> drawWorking(c, left, top, a, t)
                State.APPROVAL -> drawApproval(c, left, top, a, t)
                State.DONE -> drawLine(c, left, top, a, GREEN, "check", doneText, ai)
                State.STOPPED -> drawLine(c, left, top, a, RED, "power", "Control stopped", "by you")
                else -> Unit
            }
            c.restore()
            if (animating()) postInvalidateOnAnimation()
        }

        private fun drawSmall(c: Canvas, left: Float, top: Float, a: Float) {
            if (curW < px(120f)) return
            val col = modeColor()
            val y = top + curH / 2
            circle(c, left + px(16f), y, px(7f), col, 0.25f * a)
            circle(c, left + px(16f), y, px(3.8f), col, a)
            val label = if (mode == Mode.VIEW) "View" else if (lastAt > 0 && SystemClock.elapsedRealtime() - lastAt < 120_000) ai else "Control"
            text(c, label, left + px(26f), y + px(3.8f), 10.5f, Color.WHITE, true, curW / 2 - px(38f), a)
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

        private fun drawWorking(c: Canvas, left: Float, top: Float, a: Float, t: Long) {
            if (a <= 0.01f) return
            val w = curW
            val ax = left + px(30f)
            val ay = top + px(44f)
            circle(c, ax, ay, px(15f), avatarColor(ai), a)
            text(c, ai.take(1).uppercase(), ax, ay + px(5f), 14f, Color.WHITE, true, px(30f), a, Paint.Align.CENTER)
            // slow turning ring = "working"
            val working = state == State.WORKING
            stroke.color = modeColor()
            stroke.strokeWidth = px(2f)
            stroke.alpha = (255 * a).toInt()
            if (working) {
                val ang = ((t - born) % 2400L) / 2400f * 360f
                c.save(); c.rotate(ang, ax, ay)
                stroke.pathEffect = DashPathEffect(floatArrayOf(px(70f) * 0.52f, px(46f) * 0.52f), 0f)
                c.drawCircle(ax, ay, px(18.5f), stroke)
                stroke.pathEffect = null
                c.restore()
            } else {
                stroke.alpha = (90 * a).toInt()
                c.drawCircle(ax, ay, px(18.5f), stroke)
            }
            val nameW = run { tp.textSize = px(12f); tp.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); tp.measureText(ai) }
            text(c, ai, left + px(54f), top + px(39f), 12f, Color.WHITE, true, w - px(130f), a)
            val modeWord = if (mode == Mode.VIEW || !aiControl) "· View only" else "· Control"
            text(c, modeWord, left + px(60f) + nameW, top + px(39f), 10.5f, GREY, false, px(90f), a)
            text(c, now.ifEmpty { "Working" }, left + px(54f), top + px(58f), 13.5f, Color.WHITE, false, w - px(130f), a)
            // Stop button
            stopRect = RectF(left + w - px(56f), top + px(30f), left + w - px(16f), top + px(58f))
            fill.color = 0xFF2A1513.toInt(); fill.alpha = (255 * a).toInt()
            c.drawRoundRect(stopRect, px(14f), px(14f), fill)
            fill.color = RED; fill.alpha = (255 * a).toInt()
            val s = px(5f)
            c.drawRoundRect(RectF(stopRect.centerX() - s, stopRect.centerY() - s, stopRect.centerX() + s, stopRect.centerY() + s), px(1.5f), px(1.5f), fill)
            if (next != null && curH > px(86f)) {
                fill.color = 0xFF1E2326.toInt(); fill.alpha = (255 * a).toInt()
                c.drawRect(left + px(18f), top + px(73f), left + w - px(18f), top + px(73f) + px(1f), fill)
                text(c, "NEXT", left + px(18f), top + px(89f), 9f, DIM, true, px(40f), a, spacing = 0.08f)
                text(c, next ?: "", left + px(52f), top + px(89f), 11f, 0xFFC9CFD3.toInt(), false, w - px(140f), a)
                // moving dashes
                val k = ((t - born) / 260L % 4).toInt()
                for (i in 0 until 4) {
                    val on = working && i == k
                    fill.color = if (on) modeColor() else FAINT
                    fill.alpha = (255 * a).toInt()
                    val x = left + w - px(74f) + i * px(14f)
                    c.drawRoundRect(RectF(x, top + px(84f), x + px(10f), top + px(89f)), px(2.5f), px(2.5f), fill)
                }
            }
        }

        private fun drawApproval(c: Canvas, left: Float, top: Float, a: Float, t: Long) {
            if (a <= 0.01f) return
            val w = curW
            val ax = left + px(30f); val ay = top + px(44f)
            val pulse = (sin((t - born) / 500.0 * PI) * 0.5 + 0.5).toFloat()
            circle(c, ax, ay, px(15f) + px(2f) * pulse, 0xFF3A2C14.toInt(), a)
            drawIcon(c, "alert", ax, ay, px(7f), AMBER, a)
            text(c, "Needs your OK", left + px(54f), top + px(40f), 12f, AMBER, true, w - px(120f), a)
            text(c, "$ai wants to ${approvalText.replaceFirstChar { it.lowercase() }}", left + px(54f), top + px(59f), 12f, Color.WHITE, false, w - px(80f), a)
            val left2 = ((approvalEnds - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
            text(c, "0:%02d".format(left2), left + w - px(20f), top + px(40f), 11f, GREY, true, px(50f), a, Paint.Align.RIGHT)
        }

        private fun drawLine(c: Canvas, left: Float, top: Float, a: Float, col: Int, icon: String, main: String, side: String) {
            if (a <= 0.01f) return
            val w = curW
            val ix = left + px(28f); val iy = top + px(36f)
            circle(c, ix, iy, px(12f), (col and 0x00FFFFFF) or 0x33000000, a)
            drawIcon(c, icon, ix, iy, px(6.5f), col, a)
            text(c, main, left + px(48f), top + px(41f), 12.5f, Color.WHITE, true, w - px(120f), a)
            text(c, side, left + w - px(18f), top + px(41f), 10.5f, GREY, false, px(70f), a, Paint.Align.RIGHT)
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
