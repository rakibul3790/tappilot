package com.rakib.tappilot

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One AI task on the screen (Control mode only).
 *
 *  IDLE     no task: the user's touches work as usual, no bubble.
 *  RUNNING  the AI is working: only the bubble and the island take touches (TouchShield).
 *  PAUSED   the AI waits; the screen stays blocked; Resume goes on with the same task.
 *  USER     "Take control": the user can use the whole screen, the AI waits. "Hand back" makes
 *           the AI read the screen again before its next action.
 *
 * Starts by itself with the AI's first command in Control mode. Ends when the AI calls
 * finish_task (phone goes back to the app the task came from), on Off / Stop, or after a quiet time.
 * State changes run on the main thread; [awaitGo] is called from the command thread.
 */
object AiSession {
    enum class State(val wire: String) { IDLE("idle"), RUNNING("ai"), PAUSED("paused"), USER("user") }

    @Volatile var state = State.IDLE
        private set
    @Volatile var aiName = "AI"
        private set
    /** App on screen when the task started (usually the AI app the user typed in). */
    @Volatile private var originPkg: String? = null
    /** After Hand back: the next action must read the screen first. */
    @Volatile private var needsReread = false
    @Volatile private var lastCmdAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val idleCheck = object : Runnable {
        override fun run() {
            val quiet = SystemClock.elapsedRealtime() - lastCmdAt
            val limit = when (state) {
                State.RUNNING -> Config.SESSION_IDLE_MS
                State.PAUSED -> Config.SESSION_PAUSE_MAX_MS
                State.USER -> Config.SESSION_USER_MAX_MS
                State.IDLE -> return
            }
            if (quiet >= limit) end("quiet") else main.postDelayed(this, 5_000)
        }
    }

    fun addListener(l: () -> Unit) = listeners.add(l)

    private fun set(s: State) {
        if (state == s) return
        state = s
        synchronized(lock) { lock.notifyAll() }
        TouchShield.update()
        BubbleOverlay.update()
        RelayService.stateChanged()
        for (l in listeners) l()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Called for every AI command that will touch the screen (Control mode). Any thread. */
    fun commandStarting(svc: PhoneAccessibilityService, ai: String) {
        lastCmdAt = SystemClock.elapsedRealtime()
        if (state != State.IDLE) return
        val pkg = try { svc.currentPackage() } catch (e: Exception) { null }
        val latch = java.util.concurrent.CountDownLatch(1)
        onMain {
            if (state == State.IDLE && ModeManager.mode == Mode.CONTROL) {
                aiName = ai
                originPkg = pkg?.takeIf { isReturnable(svc, it) }
                needsReread = false
                set(State.RUNNING)
                main.removeCallbacks(idleCheck)
                main.postDelayed(idleCheck, 5_000)
                ActivityLog.add(ai, "session", "Started a task", ActivityLog.Result.INFO)
            }
            latch.countDown()
        }
        latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /**
     * Before a command runs: wait while paused or while the user has control.
     * Sends a "paused" progress now and then so the relay keeps waiting. Throws when it waited too long.
     */
    fun awaitGo(id: String, cancelled: () -> Boolean, isAction: Boolean) {
        val until = SystemClock.elapsedRealtime() + Config.PAUSE_WAIT_MS
        var lastPing = 0L
        while (state == State.PAUSED || state == State.USER) {
            if (cancelled()) throw CmdError("cancelled", "The command was cancelled.")
            if (ModeManager.mode == Mode.OFF) throw CmdError("mode_off", "${Config.APP_NAME} was switched Off.")
            val now = SystemClock.elapsedRealtime()
            if (now > until) {
                throw if (state == State.USER) CmdError("user_has_control",
                    "The user is using the phone (Take control). Wait, then call device_status; when control_state is \"ai\" again, read the screen and go on.")
                else CmdError("paused_by_user",
                    "The user paused you on the phone. Wait, then call device_status; when control_state is \"ai\" again, go on with the same task.")
            }
            if (now - lastPing > 8_000) {
                lastPing = now
                RelayService.send(org.json.JSONObject().put("type", "progress").put("id", id).put("status", "paused"))
            }
            lastCmdAt = now
            synchronized(lock) { lock.wait(1_000) }
        }
        lastCmdAt = SystemClock.elapsedRealtime()
        if (isAction && needsReread) {
            needsReread = false
            throw CmdError("screen_changed_by_user",
                "The user used the phone and handed it back. Nothing was done. Read the screen again (get_screen) and go on with the task from what you see now.")
        }
    }

    /** get_screen / screenshot read the new screen, so the next action may go on. */
    fun screenRead() { needsReread = false }

    // ---------- user buttons (bubble menu) ----------
    fun togglePause() = onMain {
        when (state) {
            State.RUNNING -> { set(State.PAUSED); ActivityLog.add(aiName, "session", "Paused by you", ActivityLog.Result.INFO) }
            State.PAUSED -> { lastCmdAt = SystemClock.elapsedRealtime(); set(State.RUNNING); ActivityLog.add(aiName, "session", "Resumed", ActivityLog.Result.INFO) }
            else -> Unit
        }
    }

    fun toggleControl() = onMain {
        when (state) {
            State.RUNNING, State.PAUSED -> {
                lastCmdAt = SystemClock.elapsedRealtime()
                set(State.USER)
                ActivityLog.add(aiName, "session", "You took control", ActivityLog.Result.INFO)
            }
            State.USER -> {
                lastCmdAt = SystemClock.elapsedRealtime()
                needsReread = true
                ScreenReader.forget()
                set(State.RUNNING)
                ActivityLog.add(aiName, "session", "You handed back", ActivityLog.Result.INFO)
            }
            else -> Unit
        }
    }

    // ---------- end ----------
    /** finish_task from the AI: go back to the app the task came from and give the screen back. */
    fun finish(svc: PhoneAccessibilityService, summary: String): org.json.JSONObject {
        val back = originPkg
        var opened = false
        if (back != null) {
            try {
                val i = svc.packageManager.getLaunchIntentForPackage(back)
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    svc.startActivity(i)
                    opened = true
                }
            } catch (e: Exception) { }
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        onMain { end("finished"); latch.countDown() }
        latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (summary.isNotBlank()) IslandOverlay.onDone(summary.take(60))
        return org.json.JSONObject()
            .put("finished", true)
            .put("returned_to", if (opened) DeviceInfo.appLabel(svc, back!!) else null)
            .put("screen_given_back", true)
    }

    fun end(reason: String) { onMain {
        if (state == State.IDLE) return@onMain
        main.removeCallbacks(idleCheck)
        originPkg = null
        needsReread = false
        set(State.IDLE)
        ActivityLog.add(aiName, "session", "Task ended ($reason)", ActivityLog.Result.INFO)
    } }

    /** Only real apps are worth going back to (not the home screen, system UI or TapPilot itself). */
    private fun isReturnable(svc: PhoneAccessibilityService, pkg: String): Boolean {
        if (pkg == svc.packageName || pkg == "com.android.systemui") return false
        if (pkg in Config.ALWAYS_REACHABLE) return false
        val home = try {
            svc.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
        } catch (e: Exception) { null }
        if (pkg == home) return false
        return svc.packageManager.getLaunchIntentForPackage(pkg) != null
    }

    init {
        ModeManager.addListener { if (ModeManager.mode != Mode.CONTROL) end("mode ${ModeManager.mode.wire}") }
    }
}
