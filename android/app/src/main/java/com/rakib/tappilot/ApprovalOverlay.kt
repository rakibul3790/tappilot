package com.rakib.tappilot

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-screen popups drawn by the Accessibility service (no "draw over apps" permission needed):
 *  - Important action popup: Allow / Deny, denies by itself after 45 s.
 *  - New AI sign-in popup.
 *  - Small indicator at the top while View or Control is on (tap it to stop).
 */
object ApprovalOverlay {
    enum class Answer { ALLOW, DENY, TIMEOUT, UNAVAILABLE }

    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var popup: Popup? = null
    private var indicator: View? = null
    private val modeListener: () -> Unit = { updateIndicator() }

    /** True while any popup waits for the user. Commands are refused meanwhile. */
    @Volatile
    var busy = false
        private set

    private class Popup(val cmdId: String?, val view: View, val done: (Answer) -> Unit, val tick: Runnable)

    private const val ACC = 0xFF2E6B5E.toInt()
    private const val AMBER = 0xFFA06A1A.toInt()
    private const val DANGER = 0xFFB5473A.toInt()
    private const val T1 = 0xFF1C1C1C.toInt()
    private const val T2 = 0xFF6B6B6B.toInt()

    fun onServiceUp(s: PhoneAccessibilityService) {
        main.post {
            svc = s
            ModeManager.removeListener(modeListener)
            ModeManager.addListener(modeListener)
            updateIndicator()
        }
    }

    fun onServiceDown() {
        main.post {
            finish(Answer.UNAVAILABLE)
            removeIndicator()
            ModeManager.removeListener(modeListener)
            svc = null
        }
    }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    private fun dp(v: Int): Int = ((svc?.resources?.displayMetrics?.density ?: 3f) * v).toInt()

    private fun params(gravity: Int, fullWidth: Boolean): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            if (fullWidth) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }

    private fun roundBg(color: Int, radius: Int, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(svc).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun card(title: String, lines: List<Pair<String, Int>>, allowLabel: String,
                     onAnswer: (Boolean) -> Unit, countdown: TextView): View {
        val box = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.WHITE, 22, 0xFFE8E6E1.toInt())
            setPadding(dp(20), dp(18), dp(20), dp(16))
            elevation = dp(8).toFloat()
        }
        box.addView(text(title, 17f, T1, true))
        for ((line, color) in lines) {
            box.addView(text(line, 14f, color).apply { setPadding(0, dp(6), 0, 0) })
        }
        val row = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, 0)
        }
        val shownAt = SystemClock.elapsedRealtime()
        val deny = Button(svc).apply {
            text = "Deny"
            setTextColor(DANGER)
            background = roundBg(Color.WHITE, 14, 0xFFE8E6E1.toInt())
            setOnClickListener { onAnswer(false) }
        }
        val allow = Button(svc).apply {
            text = allowLabel
            setTextColor(Color.WHITE)
            background = roundBg(ACC, 14)
            // Ignore taps in the first second so a stray tap can't approve.
            setOnClickListener { if (SystemClock.elapsedRealtime() - shownAt > 1000) onAnswer(true) }
        }
        row.addView(deny, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        row.addView(allow, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) })
        box.addView(row)
        countdown.setPadding(0, dp(10), 0, 0)
        countdown.gravity = Gravity.CENTER
        box.addView(countdown)
        val outer = LinearLayout(svc).apply {
            setPadding(dp(12), dp(12), dp(12), dp(28))
            addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        return outer
    }

    /** Main thread only. Shows a popup that ends with an answer exactly once. */
    private fun show(cmdId: String?, title: String, lines: List<Pair<String, Int>>, allowLabel: String,
                     timeoutMs: Long, done: (Answer) -> Unit): Boolean {
        val w = wm() ?: return false
        if (popup != null) return false
        val countdown = text("", 12f, T2)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        lateinit var p: Popup
        val tick = object : Runnable {
            override fun run() {
                val left = ((end - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
                countdown.text = "Denies by itself in 0:%02d if you do nothing".format(left)
                if (left <= 0) finish(Answer.TIMEOUT) else main.postDelayed(this, 500)
            }
        }
        val view = card(title, lines, allowLabel, { allow -> finish(if (allow) Answer.ALLOW else Answer.DENY) }, countdown)
        p = Popup(cmdId, view, done, tick)
        try {
            w.addView(view, params(Gravity.BOTTOM, true))
        } catch (e: Exception) {
            return false
        }
        popup = p
        busy = true
        tick.run()
        return true
    }

    private fun finish(answer: Answer) {
        val p = popup ?: return
        popup = null
        busy = false
        main.removeCallbacks(p.tick)
        try { wm()?.removeView(p.view) } catch (e: Exception) { }
        p.done(answer)
    }

    /** Called from the command thread. Blocks until the user answers or 45 s pass. */
    fun askImportant(ai: String, action: String, intent: String, reason: String, cmdId: String): Answer {
        val result = AtomicReference(Answer.UNAVAILABLE)
        val latch = CountDownLatch(1)
        main.post {
            val lines = mutableListOf("$ai wants to:" to T2, action to T1)
            if (intent.isNotBlank()) lines.add("Reason given: \u201C${intent.take(160)}\u201D" to T2)
            lines.add(reason to AMBER)
            val shown = show(cmdId, "Important action", lines, "Allow", Config.APPROVAL_SECONDS * 1000L) { a ->
                result.set(a); latch.countDown()
            }
            if (!shown) latch.countDown()
        }
        if (!latch.await(Config.APPROVAL_SECONDS + 10L, TimeUnit.SECONDS)) {
            main.post { if (popup?.cmdId == cmdId) finish(Answer.TIMEOUT) }
            return Answer.TIMEOUT
        }
        return result.get()
    }

    /** Main thread. Returns false if the popup can't be shown (then a notification is used). */
    fun showAiSignIn(name: String, host: String, ttlMs: Long, cb: (Boolean, String) -> Unit): Boolean {
        val lines = listOf(
            "$name is signing in to control this phone." to T1,
            "From: $host" to T2,
            "Deny if you didn't just add it." to AMBER,
        )
        return show(null, "New AI wants access", lines, "Allow", ttlMs.coerceIn(10_000L, 120_000L)) { a ->
            cb(a == Answer.ALLOW, name)
        }
    }

    /** Mode turned Off or link lost: any open command popup is denied. */
    fun denyCommandPopup() {
        main.post { if (popup?.cmdId != null) finish(Answer.DENY) }
    }

    fun cancelFor(cmdId: String) {
        main.post { if (popup?.cmdId == cmdId) finish(Answer.DENY) }
    }

    // ---------- indicator ----------
    private fun updateIndicator() {
        val mode = ModeManager.mode
        if (mode == Mode.OFF) { removeIndicator(); return }
        val w = wm() ?: return
        removeIndicator()
        val color = if (mode == Mode.CONTROL) ACC else AMBER
        val v = text("\u25CF  ${Config.APP_NAME}: ${mode.label}   \u25A0 Stop", 12f, Color.WHITE, true).apply {
            background = roundBg(color, 16)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { ModeManager.set(Mode.OFF, "indicator") }
        }
        val lp = params(Gravity.TOP or Gravity.CENTER_HORIZONTAL, false).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            y = dp(34)
        }
        try {
            w.addView(v, lp)
            indicator = v
        } catch (e: Exception) { }
    }

    private fun removeIndicator() {
        val v = indicator ?: return
        indicator = null
        try { wm()?.removeView(v) } catch (e: Exception) { }
    }
}
