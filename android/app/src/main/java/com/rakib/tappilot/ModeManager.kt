package com.rakib.tappilot

import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

enum class Mode(val wire: String, val label: String) {
    OFF("off", "Off"),
    VIEW("view", "View only"),
    CONTROL("control", "Control on"),
}

/**
 * Current mode. It is kept in memory only, so after a restart (or the app being killed)
 * the phone is always back to Off.
 */
object ModeManager {
    // Handler deadlines exclude deep sleep. Authorize against elapsed time on
    // every read, even before the main thread processes its first wake-up event.
    private data class Grant(val granted: Mode, val until: Long)
    @Volatile private var grant = Grant(Mode.OFF, 0L)
    val mode: Mode
        get() {
            val observed = grant
            if (observed.until == 0L || SystemClock.elapsedRealtime() < observed.until) return observed.granted
            main.post { if (grant === observed) set(Mode.OFF, "auto-off") }
            return Mode.OFF
        }

    fun remainingMs(): Long = (grant.until - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val autoOff = Runnable { set(Mode.OFF, "auto-off") }

    fun set(newMode: Mode, reason: String = "you") {
        val change = Runnable {
            val old = grant.granted
            main.removeCallbacks(autoOff)
            val mins = Prefs.autoOffMinutes
            val deadline = if (newMode != Mode.OFF && mins > 0) {
                main.postDelayed(autoOff, mins * 60_000L)
                SystemClock.elapsedRealtime() + mins * 60_000L
            } else 0L
            grant = Grant(newMode, deadline)
            if (newMode == Mode.OFF || (old == Mode.CONTROL && newMode != Mode.CONTROL)) CommandExecutor.denyPending()
            if (old != newMode) ActivityLog.add(null, "mode", "${newMode.label} ($reason)", ActivityLog.Result.INFO)
            for (l in listeners) l()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) change.run() else main.post(change)
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
}

