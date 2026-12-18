package com.rakib.tappilot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast

/**
 * Invisible layer over the apps while the AI works (RUNNING / PAUSED), so the user's taps don't
 * disturb it. The status bar and the navigation bar stay free on purpose: Home, Back and the
 * notification shade always work, so the user can never be locked out.
 * Touches that land on the island or the bubble are handed to them, so those keep working
 * whatever window is on top. During the AI's own gestures the layer lets touches through.
 */
object TouchShield {
    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var view: ShieldView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var lastHint = 0L

    /** Windows that must keep working above the shield: island and bubble (and its menu). */
    interface Target {
        /** Screen rect of the window, or null when hidden. */
        fun screenRect(): Rect?
        fun deliver(e: MotionEvent)
    }
    private val targets = ArrayList<Target>()

    fun addTarget(t: Target) { if (t !in targets) targets.add(t) }

    fun attach(s: PhoneAccessibilityService) { svc = s; update() }

    fun detach() { remove(); svc = null }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    /** Show or hide for the current session state. Main thread. */
    fun update() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { update() }; return }
        val want = AiSession.state == AiSession.State.RUNNING || AiSession.state == AiSession.State.PAUSED
        if (want) show() else remove()
    }

    private fun show() {
        if (view != null) return
        val s = svc ?: return
        val w = wm() ?: return
        val m = w.currentWindowMetrics
        val ins = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        val b = m.bounds
        val v = ShieldView(s)
        val p = WindowManager.LayoutParams(
            b.width() - ins.left - ins.right,
            b.height() - ins.top - ins.bottom,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ins.left
            y = ins.top
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TapPilot shield"
        }
        try { w.addView(v, p) } catch (e: Exception) { return }
        view = v; lp = p
    }

    private fun remove() {
        val v = view ?: return
        view = null; lp = null
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }

    /** Let the AI's own gesture through (called with the island's pass-through). Main thread. */
    fun passMain(on: Boolean) {
        val v = view ?: return
        val p = lp ?: return
        p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm()?.updateViewLayout(v, p) } catch (e: Exception) { }
    }

    private fun hint(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastHint < 2500) return
        lastHint = now
        BubbleOverlay.wiggle()
        val msg = if (AiSession.state == AiSession.State.PAUSED) "${AiSession.aiName} is paused. Tap the round button to take control."
        else "${AiSession.aiName} is using the screen. Tap the round button to take control."
        try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() } catch (e: Exception) { }
    }

    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class ShieldView(ctx: Context) : View(ctx) {
        private var target: Target? = null
        private val loc = IntArray(2)

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                target = targets.firstOrNull { it.screenRect()?.contains(e.rawX.toInt(), e.rawY.toInt()) == true }
                if (target == null) hint(context)
            }
            target?.let { t ->
                val r = t.screenRect()
                if (r != null) {
                    getLocationOnScreen(loc)
                    val copy = MotionEvent.obtain(e)
                    copy.offsetLocation((loc[0] - r.left).toFloat(), (loc[1] - r.top).toFloat())
                    t.deliver(copy)
                    copy.recycle()
                }
            }
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) target = null
            return true // everything else is eaten
        }
    }

    /** For tests in the field: is the shield up right now? */
    fun isUp(): Boolean = view != null
}
