package com.rakib.tappilot

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import org.json.JSONObject

object DeviceInfo {
    fun isLocked(ctx: Context): Boolean = ctx.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked

    /** PIN, pattern, password or fingerprint lock (only the user can pass it). */
    fun secureLock(ctx: Context): Boolean = ctx.getSystemService(KeyguardManager::class.java)!!.isDeviceSecure

    fun screenOn(ctx: Context): Boolean = ctx.getSystemService(PowerManager::class.java)!!.isInteractive

    fun battery(ctx: Context): Int =
        ctx.getSystemService(BatteryManager::class.java)!!.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    fun charging(ctx: Context): Boolean = ctx.getSystemService(BatteryManager::class.java)!!.isCharging

    /** Full screen size in pixels (what tap/swipe coordinates use). */
    @Suppress("DEPRECATION")
    fun screenSize(ctx: Context): Pair<Int, Int> {
        val d = ctx.getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        d.getRealMetrics(m)
        return m.widthPixels to m.heightPixels
    }

    fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    fun status(ctx: Context): JSONObject {
        val health = A11yHealth.probe(ctx)
        val pkg = health.pkg
        val (w, h) = screenSize(ctx)
        val o = JSONObject()
            .put("app", Config.APP_NAME)
            .put("app_version", Config.VERSION)
            .put("mode", ModeManager.mode.wire)
            .put("control_state", AiSession.state.wire)
            .put("locked", isLocked(ctx))
            .put("screen_on", screenOn(ctx))
            .put("secure_lock", secureLock(ctx))
            .put("can_wake", Prefs.allowWake)
            .put("link", RelayService.linkState)
            .put("battery", battery(ctx))
            .put("charging", charging(ctx))
            .put("accessibility", health.usable)
            .put("accessibility_detail", A11yHealth.json(health))
            .put("screen", JSONObject().put("width", w).put("height", h))
            .put("island_camera", IslandOverlay.cameraInfo())

        if (pkg != null) {
            if (Prefs.isBlocked(pkg)) o.put("foreground_app", JSONObject().put("blocked", true))
            else o.put("foreground_app", JSONObject().put("package", pkg).put("name", appLabel(ctx, pkg)))
        }
        if (ModeManager.offAt > 0) o.put("auto_off_in_s", ((ModeManager.offAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0))
        return o
    }
}
