package com.rakib.tappilot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.rakib.tappilot.ui.Palette
import com.rakib.tappilot.ui.Ui
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-screen popups drawn by the Accessibility service (no "draw over apps" permission needed):
 *  - Allow card for Important actions: Allow / Deny, denies by itself after 45 s.
 *  - New AI sign-in card.
 * Also starts the Dynamic Island and the AI cursor when the service comes up.
 */
object ApprovalOverlay {
    enum class Answer { ALLOW, DENY, TIMEOUT, UNAVAILABLE }

    private val main = Handler(Looper.getMainLooper())
    private var svc: PhoneAccessibilityService? = null
    private var popup: Popup? = null
    private val modeListener: () -> Unit = {
        IslandOverlay.onMode()
        if (ModeManager.mode != Mode.CONTROL) CursorOverlay.hideNow()
    }

    /** True while any popup waits for the user. Commands are refused meanwhile. */
    @Volatile
    var busy = false
        private set

    private class Popup(val cmdId: String?, val view: View, val done: (Answer) -> Unit, val tick: Runnable)

    fun onServiceUp(s: PhoneAccessibilityService) {
        main.post {
            svc = s
            IslandOverlay.attach(s)
            CursorOverlay.attach(s)
            TouchShield.attach(s)
            EdgeGlow.attach(s)
            BubbleOverlay.attach(s)
            ActivityPill.attach(s)
            ModeManager.removeListener(modeListener)
            ModeManager.addListener(modeListener)
        }
    }

    fun onServiceDown() {
        main.post {
            finish(Answer.UNAVAILABLE)
            ModeManager.removeListener(modeListener)
            IslandOverlay.detach()
            CursorOverlay.detach()
            ActivityPill.detach()
            BubbleOverlay.detach()
            EdgeGlow.detach()
            TouchShield.detach()
            svc = null
        }
    }

    private fun wm(): WindowManager? = svc?.getSystemService(WindowManager::class.java)

    private fun dp(v: Int): Int = ((svc?.resources?.displayMetrics?.density ?: 3f) * v).toInt()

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
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        }

    /** Circle that empties as time runs out, with seconds inside. */
    @SuppressLint("ViewConstructor")
    private class Ring(ctx: Context, val p: Palette, val total: Long, val end: Long) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 3 * d }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER; textSize = 12 * d; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        override fun onDraw(c: Canvas) {
            val left = (end - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            val f = left.toFloat() / total
            val r = RectF(3 * d, 3 * d, width - 3 * d, height - 3 * d)
            paint.color = p.line
            c.drawArc(r, 0f, 360f, false, paint)
            paint.color = if (left < 10_000) p.danger else p.amber
            c.drawArc(r, -90f, 360f * f, false, paint)
            tp.color = p.t1
            c.drawText(((left + 999) / 1000).toString(), width / 2f, height / 2f + 4 * d, tp)
            if (left > 0) postInvalidateDelayed(200)
        }
    }

    private fun avatarColor(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("claude") -> 0xFFD97757.toInt()
            n.contains("gpt") || n.contains("openai") -> 0xFF10A37F.toInt()
            n.contains("gemini") -> 0xFF4C8DF6.toInt()
            else -> 0xFF5D6B8A.toInt()
        }
    }

    private fun card(p: Palette, ai: String, kicker: String, title: String, details: List<Pair<String, String>>, warn: String,
                     allowLabel: String, timeoutMs: Long, end: Long, thumbs: List<android.graphics.Bitmap>,
                     onAnswer: (Boolean) -> Unit): View {
        val s = svc!!
        val box = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(p.surf, 24, p.line)
            setPadding(dp(20), dp(18), dp(20), dp(14))
            elevation = dp(10).toFloat()
        }
        // head: avatar, "Claude wants to", title, ring
        val head = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val av = TextView(s).apply {
            text = ai.take(1).uppercase()
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundBg(avatarColor(ai), 21)
        }
        head.addView(av, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) })
        val col = LinearLayout(s).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(kicker, 13f, p.t2))
        col.addView(text(title, 17f, p.t1, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        head.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ring(s, p, timeoutMs, end), LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        box.addView(head)

        if (details.isNotEmpty()) {
            val det = LinearLayout(s).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(p.surf2, 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            for ((k, v) in details) {
                val r = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(3), 0, dp(3)) }
                r.addView(text(k.uppercase(), 10.5f, p.t3, true).apply { letterSpacing = 0.08f; setPadding(0, dp(2), 0, 0) },
                    LinearLayout.LayoutParams(dp(54), LinearLayout.LayoutParams.WRAP_CONTENT))
                r.addView(text(v, 13.5f, p.t1).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                det.addView(r)
            }
            box.addView(det, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            })
        }
        if (thumbs.isNotEmpty()) {
            // What will be shared: small pictures so the user sees exactly what goes.
            val strip = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
            for (b in thumbs.take(5)) {
                strip.addView(android.widget.ImageView(s).apply {
                    setImageBitmap(b)
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    background = roundBg(p.surf2, 10)
                }, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(6) })
            }
            if (thumbs.size > 5) strip.addView(text("+${thumbs.size - 5}", 14f, p.t2, true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(dp(40), dp(56)))
            box.addView(strip)
        }
        if (warn.isNotBlank()) {
            val w = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, 0) }
            w.addView(View(s).apply { background = roundBg(p.amber, 4) }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            val manual = warn == ImportantDetector.MANUAL_REASON
            w.addView(text(if (manual) warn else "Important · $warn", 13f, if (manual) p.t2 else p.amber, true))
            box.addView(w)
        }
        val row = LinearLayout(s).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, 0) }
        val shownAt = SystemClock.elapsedRealtime()
        val deny = text("Deny", 15f, p.danger, true).apply {
            gravity = Gravity.CENTER
            background = roundBg(p.surf, 14, p.danger)
            setOnClickListener { onAnswer(false) }
        }
        val allow = text(allowLabel, 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = roundBg(p.ok, 14)
            // Ignore taps in the first second so a stray tap can't approve.
            setOnClickListener { if (SystemClock.elapsedRealtime() - shownAt > 1000) onAnswer(true) }
        }
        row.addView(deny, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(6) })
        row.addView(allow, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginStart = dp(6) })
        box.addView(row)
        box.addView(text("Denies by itself if you do nothing", 12f, p.t3).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val outer = FrameLayout(s).apply {
            setPadding(dp(12), dp(12), dp(12), dp(28))
            addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        box.translationY = dp(60).toFloat()
        box.alpha = 0f
        box.animate().translationY(0f).alpha(1f).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
        return outer
    }

    /** Main thread only. Shows a popup that ends with an answer exactly once. */
    private fun show(cmdId: String?, ai: String, kicker: String, title: String, details: List<Pair<String, String>>, warn: String,
                     allowLabel: String, timeoutMs: Long, thumbs: List<android.graphics.Bitmap> = emptyList(),
                     done: (Answer) -> Unit): Boolean {
        val s = svc ?: return false
        val w = wm() ?: return false
        if (popup != null) return false
        val p = Ui.resolve(s)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        lateinit var pp: Popup
        val tick = object : Runnable {
            override fun run() {
                if (SystemClock.elapsedRealtime() >= end) finish(Answer.TIMEOUT) else main.postDelayed(this, 500)
            }
        }
        val view = card(p, ai, kicker, title, details, warn, allowLabel, timeoutMs, end, thumbs) { allow ->
            finish(if (allow) Answer.ALLOW else Answer.DENY)
        }
        pp = Popup(cmdId, view, done, tick)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM }
        try {
            w.addView(view, lp)
        } catch (e: Exception) {
            return false
        }
        popup = pp
        busy = true
        if (cmdId != null) IslandOverlay.onApproval(ai, title, end)
        tick.run()
        return true
    }

    private fun finish(answer: Answer) {
        val p = popup ?: return
        popup = null
        busy = false
        main.removeCallbacks(p.tick)
        try { wm()?.removeView(p.view) } catch (e: Exception) { }
        if (p.cmdId != null) IslandOverlay.onApprovalEnd()
        p.done(answer)
    }

    /** Called from the command thread. Blocks until the user answers or 45 s pass. */
    fun askImportant(ai: String, title: String, details: List<Pair<String, String>>, reason: String, cmdId: String,
                     thumbs: List<android.graphics.Bitmap> = emptyList()): Answer {
        val result = AtomicReference(Answer.UNAVAILABLE)
        val latch = CountDownLatch(1)
        main.post {
            val shown = show(cmdId, ai, "$ai wants to", title, details, reason, "Allow", Config.APPROVAL_SECONDS * 1000L, thumbs) { a ->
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
        val details = listOf("Name" to name, "From" to host)
        return show(null, name, "New AI wants access", "$name wants to control this phone", details,
            "Deny if you didn't just add it", "Allow", ttlMs.coerceIn(10_000L, 120_000L)) { a ->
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
}
