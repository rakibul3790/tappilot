package com.rakib.tappilot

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
    @Volatile
    var mode: Mode = Mode.OFF
        private set

    /** Wall-clock time when the mode turns itself off, 0 = never / already off. */
    @Volatile
    var offAt: Long = 0L
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val autoOff = Runnable { set(Mode.OFF, "auto-off") }

    fun set(newMode: Mode, reason: String = "you") {
        val change = Runnable {
            val old = mode
            mode = newMode
            main.removeCallbacks(autoOff)
            val mins = Prefs.autoOffMinutes
            offAt = if (newMode != Mode.OFF && mins > 0) {
                main.postDelayed(autoOff, mins * 60_000L)
                System.currentTimeMillis() + mins * 60_000L
            } else 0L
            if (newMode == Mode.OFF || (old == Mode.CONTROL && newMode != Mode.CONTROL)) CommandExecutor.denyPending()
            if (old != newMode) ActivityLog.add(null, "mode", "${newMode.label} ($reason)", ActivityLog.Result.INFO)
            for (l in listeners) l()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) change.run() else main.post(change)
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
}

