package com.rakib.tappilot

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
 * finish_task (the cursor and the button hide, Control stays on), on Off / Stop, or after a quiet time.
 * State changes run on the main thread; [awaitGo] is called from the command thread.
 */
object AiSession {
    enum class State(val wire: String) { IDLE("idle"), RUNNING("ai"), PAUSED("paused"), USER("user") }

    @Volatile var state = State.IDLE
        private set
    @Volatile var aiName = "AI"
        private set
    /** After Hand back: the next action must read the screen first. */
    @Volatile private var ownerId: String? = null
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
        EdgeGlow.update()      // before the button, so the glow window sits under it
        BubbleOverlay.update()
        ActivityPill.update()
        Waker.update()
        RelayService.stateChanged()
        for (l in listeners) l()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Called for every AI command that will touch the screen (Control mode). Any thread. */
    fun commandStarting(svc: PhoneAccessibilityService, ai: String, aiId: String?) {
        lastCmdAt = SystemClock.elapsedRealtime()
        if (state != State.IDLE) {
            requireOwner(aiId)
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        onMain {
            if (state == State.IDLE && ModeManager.mode == Mode.CONTROL) {
                ownerId = aiId
                aiName = ai
                needsReread = false
                TaskHistory.start(ai)
                set(State.RUNNING)
                main.removeCallbacks(idleCheck)
                main.postDelayed(idleCheck, 5_000)
                ActivityLog.add(ai, "session", "Started a task", ActivityLog.Result.INFO)
            }
            latch.countDown()
        }
        if (!latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) throw CmdError("busy", "Could not start the task.")
        requireOwner(aiId)
    }

    fun requireOwner(aiId: String?) {
        if (state != State.IDLE && ownerId != aiId) throw CmdError("busy", "Another AI owns this task.")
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
    /** finish_task from the AI: the whole task is done. Cursor, button and glow hide; Control stays on. */
    fun finish(svc: PhoneAccessibilityService, summary: String): org.json.JSONObject {
        val latch = java.util.concurrent.CountDownLatch(1)
        onMain { end("finished", summary); latch.countDown() }
        latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (summary.isNotBlank()) IslandOverlay.onDone(summary.take(60))
        return org.json.JSONObject()
            .put("finished", true)
            .put("screen_given_back", true)
    }

    fun end(reason: String, summary: String = "") { onMain {
        if (state == State.IDLE) return@onMain
        main.removeCallbacks(idleCheck)
        needsReread = false
        ownerId = null
        TaskHistory.end(reason, summary)
        set(State.IDLE)
        Waker.reset()
        CursorOverlay.hideNow()
        ActivityLog.add(aiName, "session", "Task ended ($reason)", ActivityLog.Result.INFO)
    } }

    init {
        ModeManager.addListener { if (ModeManager.mode != Mode.CONTROL) end("mode ${ModeManager.mode.wire}") }
    }
}

