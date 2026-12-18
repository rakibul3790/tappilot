package com.rakib.tappilot

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Checks that the Accessibility service really works, not only that an object exists.
 *
 * Seen on Samsung: after the app was closed and the phone locked/unlocked, Settings still shows
 * TapPilot as On, but Android has not (re)started the service, or the service gets no windows.
 * Before v1.1.0 the only way out was Settings > Accessibility > Off > On.
 *
 * [ensure] tries, in order, without the user: (1) a short retry, (2) re-applying the service
 * settings (makes Android send the window list again), (3) asking Android to restart the service
 * by switching our own service component off and on. If all fail, the caller gets a clear state
 * the user can act on.
 */
object A11yHealth {
    enum class State(val wire: String) {
        OK("ok"),
        OFF("off"),                  // not switched on in Android Settings
        NOT_RUNNING("not_running"),  // switched on in Settings, but Android has not started it
        NO_WINDOW("no_window"),      // running, but the screen can't be read right now
        SCREEN_OFF("screen_off"),
        LOCKED("locked"),
    }

    class Probe(val state: State, val enabledInSettings: Boolean, val connected: Boolean, val pkg: String?) {
        /** Commands may go on (lock / screen-off are checked by the caller with their own errors). */
        val usable get() = state == State.OK || state == State.SCREEN_OFF || state == State.LOCKED
    }

    @Volatile var lastRepair: String = "none"
        private set
    @Volatile private var lastRebindAt = 0L
    private val main = Handler(Looper.getMainLooper())

    private fun component(ctx: Context) = ComponentName(ctx.packageName, PhoneAccessibilityService::class.java.name)

    fun enabledInSettings(ctx: Context): Boolean {
        val raw = try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        } catch (e: Exception) { null } ?: return false
        val me = component(ctx)
        return raw.split(':').any { ComponentName.unflattenFromString(it.trim()) == me }
    }

    /** Fast check, no waiting. Safe on any thread. */
    fun probe(ctx: Context): Probe {
        val svc = PhoneAccessibilityService.instance
        val enabled = enabledInSettings(ctx)
        if (svc == null) return Probe(if (enabled) State.NOT_RUNNING else State.OFF, enabled, false, null)
        if (!DeviceInfo.screenOn(ctx)) return Probe(State.SCREEN_OFF, enabled, true, null)
        if (DeviceInfo.isLocked(ctx)) return Probe(State.LOCKED, enabled, true, null)
        val pkg = svc.currentPackage()
        return Probe(if (pkg != null) State.OK else State.NO_WINDOW, enabled, true, pkg)
    }

    /**
     * Probe and, if needed, repair. Blocks up to about [waitMs]; never call on the main thread.
     * Returns the final probe.
     */
    fun ensure(ctx: Context, waitMs: Long = 3000): Probe {
        var p = probe(ctx)
        if (p.usable || p.state == State.OFF) return p
        val end = SystemClock.elapsedRealtime() + waitMs

        // 1 + 2: service object exists but sees no window -> retry, re-apply settings.
        if (p.state == State.NO_WINDOW) {
            PhoneAccessibilityService.instance?.let { s -> onMain { s.refreshInfo() } }
            p = waitUntil(ctx, minOf(end, SystemClock.elapsedRealtime() + 1200))
            if (p.usable) { lastRepair = "refresh_info"; return p }
        }

        // 3: Settings says On but Android is not running it (or it stays blind) -> restart it.
        if (p.state == State.NOT_RUNNING || p.state == State.NO_WINDOW) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRebindAt > 15_000) {
                lastRebindAt = now
                rebind(ctx)
                p = waitUntil(ctx, end)
                lastRepair = if (p.usable) "rebind_ok" else "rebind_failed"
                return p
            }
            p = waitUntil(ctx, end)
        }
        return p
    }

    private fun waitUntil(ctx: Context, until: Long): Probe {
        var p = probe(ctx)
        while (!p.usable && SystemClock.elapsedRealtime() < until) {
            Thread.sleep(100)
            p = probe(ctx)
        }
        return p
    }

    /** Switch our own service component off and on so Android binds the service again. */
    private fun rebind(ctx: Context) {
        val pm = ctx.packageManager
        val c = component(ctx)
        try {
            pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            Thread.sleep(300)
        } catch (e: Exception) {
            // ignore, still try to enable
        } finally {
            try {
                pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            } catch (e: Exception) { }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { block(); return }
        val latch = CountDownLatch(1)
        main.post { try { block() } finally { latch.countDown() } }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    /** For device_status: proof that Accessibility really works. */
    fun json(p: Probe): JSONObject = JSONObject()
        .put("state", p.state.wire)
        .put("enabled_in_settings", p.enabledInSettings)
        .put("connected", p.connected)
        .put("screen_readable", p.state == State.OK)
        .put("last_repair", lastRepair)

    /** Plain message for the AI when a command can't run. */
    fun error(p: Probe): CmdError = when (p.state) {
        State.OFF -> CmdError("accessibility_off",
            "The ${Config.APP_NAME} Accessibility service is off in Android Settings. Ask the user to open ${Config.APP_NAME} and tap Turn on.")
        State.NOT_RUNNING -> CmdError("accessibility_not_running",
            "Accessibility is On in Android Settings, but Android has not started it, and the automatic restart did not work. " +
                "Ask the user to open ${Config.APP_NAME} and tap Fix (or Settings > Accessibility > ${Config.APP_NAME} > Off, then On).")
        State.NO_WINDOW -> CmdError("accessibility_no_window",
            "The screen could not be read right now (Android gave no window). Try again in a moment; if it repeats, ask the user to open ${Config.APP_NAME} and tap Fix.")
        else -> CmdError("failed", "Accessibility check failed.")
    }
}
