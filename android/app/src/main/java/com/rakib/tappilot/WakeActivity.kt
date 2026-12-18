package com.rakib.tappilot

import android.app.Activity
import android.app.KeyguardManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Shown over the lock screen when the AI wakes the phone. Turns the screen on.
 * Swipe-only lock: dismissed (if allowed in Settings). Secure lock: a card asks the user to
 * unlock; the Unlock button opens the system's own unlock screen. Nothing is ever typed for them.
 */
class WakeActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        current = WeakReference(this)
        val ai = intent.getStringExtra("ai")?.take(30) ?: "AI"
        val waitS = intent.getIntExtra("wait_s", 30).coerceIn(0, 60)
        val km = getSystemService(KeyguardManager::class.java)!!
        if (!km.isKeyguardLocked) { finishSoon(300); return }
        if (!km.isDeviceSecure) {
            if (Prefs.dismissSwipeLock) dismiss() else finishSoon(waitS * 1000L + 1000)
            return
        }
        setContentView(card(ai))
        finishSoon(waitS.coerceAtLeast(10) * 1000L + 2000)
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun card(ai: String): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#99000000"))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val p = dp(22f).toInt()
            setPadding(p, p, p, p)
            background = GradientDrawable().apply { cornerRadius = dp(24f); setColor(Color.parseColor("#F21C1C22")) }
        }
        box.addView(TextView(this).apply {
            text = "$ai wants to use your phone"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = "Unlock to continue. ${Config.APP_NAME} never enters your PIN, pattern or password."
            setTextColor(Color.parseColor("#C8C8D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8f).toInt(), 0, dp(16f).toInt())
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(Button(this).apply { text = "Not now"; setOnClickListener { finish() } })
        row.addView(Button(this).apply { text = "Unlock"; setOnClickListener { dismiss() } })
        box.addView(row)
        root.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            val m = dp(24f).toInt(); setMargins(m, 0, m, 0)
        })
        return root
    }

    /** Swipe lock: goes away. Secure lock: the system unlock screen shows; the user unlocks. */
    private fun dismiss() {
        getSystemService(KeyguardManager::class.java)!!.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() { finish() }
        })
    }

    private fun finishSoon(ms: Long) { main.postDelayed({ if (!isFinishing) finish() }, ms) }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var current: WeakReference<WakeActivity>? = null
        fun closeAll() { current?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
    }
}
