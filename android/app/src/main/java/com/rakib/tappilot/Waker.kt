package com.rakib.tappilot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.json.JSONObject

/**
 * Point 7: wake the screen for the AI, lock it, keep it on during a task.
 * A secure lock (PIN, pattern, password, fingerprint) is never passed: only the user unlocks,
 * on the system's own unlock screen. A swipe-only lock may be dismissed (Settings).
 */
object Waker {
    private val main = Handler(Looper.getMainLooper())
    private var keepView: View? = null
    /** keep_screen_on from the AI. */
    @Volatile private var askedOn = false

    private fun state(ctx: Context) = JSONObject()
        .put("screen_on", DeviceInfo.screenOn(ctx))
        .put("locked", DeviceInfo.isLocked(ctx))
        .put("secure_lock", DeviceInfo.secureLock(ctx))

    /** Command thread. Wakes the screen and waits up to [waitS] s for the user to unlock. */
    fun wake(svc: PhoneAccessibilityService, ai: String, waitS: Int): JSONObject {
        CommandExecutor.checkActive()
        if (!Prefs.allowWake) throw CmdError("not_allowed", "Waking the screen is off on the phone. The user can turn on Settings > Allow AI to wake screen.")
        if (DeviceInfo.screenOn(svc) && !DeviceInfo.isLocked(svc)) return state(svc).put("unlocked_by_user", false)
        val wasLocked = DeviceInfo.isLocked(svc)
        @Suppress("DEPRECATION")
        try {
            val pm = svc.getSystemService(PowerManager::class.java)
            pm?.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "${Config.APP_NAME}:wake")
                ?.acquire(3_000)
        } catch (e: Exception) { }
        try {
            svc.startActivity(Intent(svc, WakeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .putExtra("ai", ai).putExtra("wait_s", waitS))
        } catch (e: Exception) { }
        val end = SystemClock.elapsedRealtime() + waitS.coerceIn(0, 60) * 1000L + 1500
        while (SystemClock.elapsedRealtime() < end) {
            CommandExecutor.checkActive()
            if (DeviceInfo.screenOn(svc) && !DeviceInfo.isLocked(svc)) break
            Thread.sleep(250)
        }
        val unlocked = wasLocked && !DeviceInfo.isLocked(svc)
        if (unlocked) { ScreenReader.forget(); main.post { svc.refreshInfo() } }
        return state(svc).put("unlocked_by_user", unlocked && DeviceInfo.secureLock(svc))
    }

    fun lock(svc: PhoneAccessibilityService): JSONObject {
        if (!svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) throw CmdError("failed", "The phone did not lock.")
        WakeActivity.closeAll()
        return JSONObject().put("ok", true)
    }

    fun keepOn(on: Boolean): JSONObject {
        askedOn = on
        update()
        return JSONObject().put("keep_screen_on", on)
    }

    /** Screen stays on while the AI works (or the AI asked); off on Pause, Take control, finish. */
    fun reset() { askedOn = false; WakeActivity.closeAll(); update() }

    fun update() {
        main.post {
            val want = (askedOn || AiSession.state == AiSession.State.RUNNING) &&
                AiSession.state != AiSession.State.PAUSED && AiSession.state != AiSession.State.USER &&
                ModeManager.mode == Mode.CONTROL
            if (AiSession.state == AiSession.State.IDLE) askedOn = askedOn && ModeManager.mode == Mode.CONTROL
            val svc = PhoneAccessibilityService.instance
            if (want && keepView == null && svc != null) {
                try {
                    val v = View(svc)
                    val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
                    lp.gravity = Gravity.TOP or Gravity.START
                    svc.getSystemService(WindowManager::class.java)!!.addView(v, lp)
                    keepView = v
                } catch (e: Exception) { }
            } else if (!want) {
                keepView?.let { v -> try { v.context.getSystemService(WindowManager::class.java)!!.removeView(v) } catch (e: Exception) { } }
                keepView = null
            }
        }
    }
}

