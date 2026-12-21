// From android/: kotlinc app/src/main/java/com/rakib/tappilot/ModeManager.kt checks/*.kt -include-runtime -d /tmp/mode-check.jar && java -jar /tmp/mode-check.jar
package com.rakib.tappilot

import android.os.Handler
import android.os.SystemClock

object Prefs { var autoOffMinutes = 1 }
object CommandExecutor {
    var stops = 0
    fun denyPending() { stops++ }
}
object ActivityLog {
    enum class Result { INFO }
    fun add(ai: String?, type: String, detail: String, result: Result) = Unit
}

fun main() {
    check(ModeManager.mode == Mode.OFF)
    ModeManager.set(Mode.CONTROL)
    check(Handler.timers.single().first == 60_000L)
    SystemClock.elapsed += 59_999
    check(ModeManager.mode == Mode.CONTROL && ModeManager.remainingMs() == 1L)
    // Deep sleep advanced the elapsed clock while the UI callback was stalled.
    SystemClock.elapsed++
    check(ModeManager.mode == Mode.OFF && ModeManager.remainingMs() == 0L)
    check(ModeManager.mode == Mode.OFF)
    Handler.drain()
    check(CommandExecutor.stops == 1 && Handler.timers.isEmpty())

    ModeManager.set(Mode.VIEW)
    SystemClock.elapsed += 61_000
    check(ModeManager.mode == Mode.OFF)
    ModeManager.set(Mode.VIEW)
    Handler.drain()
    check(ModeManager.mode == Mode.VIEW && ModeManager.remainingMs() == 60_000L)
    check(Handler.timers.size == 1)
    ModeManager.set(Mode.CONTROL)
    ModeManager.set(Mode.VIEW)
    check(CommandExecutor.stops == 2)
    ModeManager.set(Mode.OFF)
    check(Handler.timers.isEmpty() && ModeManager.remainingMs() == 0L)
    Prefs.autoOffMinutes = 0
    ModeManager.set(Mode.VIEW)
    SystemClock.elapsed += 86_400_000
    check(ModeManager.mode == Mode.VIEW && Handler.timers.isEmpty())
    println("Mode and timer checks passed")
}
