package com.rakib.tappilot

import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Runs AI commands one at a time. Checks, in order: duplicate id, expired, mode, Accessibility,
 * lock screen, open popup, blocked app, Important popup. Every command gets exactly one result.
 */
object CommandExecutor {
    private val exec = Executors.newSingleThreadExecutor()

    /** Last 100 ids -> result JSON (null while still running). A repeated id gets the same result. */
    private val recent = object : LinkedHashMap<String, JSONObject?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject?>?) = size > Config.RECENT_IDS
    }
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private data class Permit(val id: String, val epoch: Long, val aiId: String?, val control: Boolean)
    private val permit = ThreadLocal<Permit>()

    /** Called immediately before an Android side effect; cancellation is cooperative. */
    fun checkActive() {
        val p = permit.get() ?: return
        if (!RelayService.connected || epoch.get() != p.epoch || cancelled.contains(p.id))
            throw CmdError("cancelled", "The command was cancelled.")
        if (ModeManager.mode == Mode.OFF) throw CmdError("mode_off", "Control is off.")
        if (p.control && (ModeManager.mode != Mode.CONTROL || Prefs.aiMode(p.aiId) == "view"))
            throw CmdError("view_only", "Control is not authorized.")
        if (AiSession.state in setOf(AiSession.State.PAUSED, AiSession.State.USER))
            throw CmdError("paused_by_user", "The user paused or took control.")
    }

    private val cancelled: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val VIEW_TOOLS = setOf("device_status", "screenshot", "get_screen", "list_apps", "wait_for_text")
    private val ACTION_TOOLS = setOf("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "open_url")
    private val ALL_TOOLS = VIEW_TOOLS + ACTION_TOOLS + setOf("finish_task", "run_steps", "wake_phone", "lock_phone", "keep_screen_on")
    /** Tools allowed inside run_steps. */
    private val STEP_TOOLS = setOf("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "wait_for_text")
    private const val MAX_STEPS = 10
    private const val STEPS_MAX_MS = 30_000L

    /** Goes up for every command; a step picture waits only while no newer command started. */
    @Volatile
    var cmdSeq = 0L
        private set
    @Volatile
    var lastCmdAt = 0L
        private set

    fun submit(msg: JSONObject) {
        val id = msg.optString("id")
        if (id.isEmpty()) return
        synchronized(recent) {
            if (recent.containsKey(id)) {
                recent[id]?.let { RelayService.send(it) }
                return
            }
            recent[id] = null
        }
        val acceptedEpoch = epoch.get()
        exec.execute { run(msg, acceptedEpoch) }
    }

    fun cancel(id: String) {
        cancelled.add(id)
        ApprovalOverlay.cancelFor(id)
    }

    /** Mode Off or link lost: the open popup is denied. */
    fun denyPending() {
        epoch.incrementAndGet()
        ApprovalOverlay.denyCommandPopup()
        AiSession.end("cancelled")
        Waker.reset()
    }

    private fun run(msg: JSONObject, acceptedEpoch: Long) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val id = msg.optString("id")
        val tool = msg.optString("tool")
        val args = msg.optJSONObject("args") ?: JSONObject()
        val ai = msg.optJSONObject("ai")?.optString("name")?.ifBlank { null } ?: "AI"
        val aiId = msg.optJSONObject("ai")?.optString("id")?.ifBlank { null }
        val sentAt = msg.optLong("sent_at", 0)
        val ttl = msg.optLong("ttl_ms", 15_000)
        val serverNow = System.currentTimeMillis() + RelayService.serverOffsetMs

        var logResult = ActivityLog.Result.OK
        var detail = ImportantDetector.summary(tool, args)
        val result = JSONObject().put("type", "result").put("id", id)
        try {
            if (acceptedEpoch != epoch.get() || cancelled.contains(id)) throw CmdError("cancelled", "The command was cancelled.")
            if (sentAt > 0 && serverNow - sentAt > ttl) throw CmdError("expired", "The command arrived too late and was not run.")
            permit.set(Permit(id, acceptedEpoch, aiId, tool !in VIEW_TOOLS && tool != "finish_task"))
            val out = execute(id, tool, args, ai, aiId)
            if (tool != "device_status") checkActive()
            result.put("ok", true).put("data", out.data)
            out.imageB64?.let { result.put("image_b64", it).put("mime", "image/jpeg") }
        } catch (e: CmdError) {
            result.put("ok", false).put("error", JSONObject().put("code", e.code).put("message", e.message))
            logResult = when (e.code) {
                "denied_by_user", "approval_timeout" -> ActivityLog.Result.DENIED
                "blocked_app", "blocked_field" -> ActivityLog.Result.BLOCKED
                else -> ActivityLog.Result.FAILED
            }
            detail = "$detail · ${e.code}"
        } catch (e: Exception) {
            result.put("ok", false).put("error", JSONObject().put("code", "failed").put("message", e.message ?: e.javaClass.simpleName))
            logResult = ActivityLog.Result.FAILED
        }
        permit.remove()
        if (tool != "device_status") {
            IslandOverlay.onCommandEnd()
            CursorOverlay.idle()
        }
        result.put("took_ms", android.os.SystemClock.elapsedRealtime() - startedAt)
        synchronized(recent) { recent[id] = result }
        cancelled.remove(id)
        RelayService.send(result)
        if (tool != "device_status") ActivityLog.add(ai, tool, detail, logResult)
    }

    private class Out(val data: JSONObject, val imageB64: String? = null)

    /**
     * Point 6: several actions in one command. Each step goes through every normal check
     * (mode, lock, blocked app, allowed apps, Important popup). Stops at the first failure.
     */
    private fun runSteps(id: String, args: JSONObject, ai: String, aiId: String?): Out {
        val steps = args.optJSONArray("steps") ?: throw CmdError("bad_arguments", "steps must be a list.")
        if (steps.length() == 0) throw CmdError("bad_arguments", "steps is empty.")
        if (steps.length() > MAX_STEPS) throw CmdError("bad_arguments", "At most $MAX_STEPS steps.")
        val stopOnError = args.optBoolean("stop_on_error", true)
        val results = org.json.JSONArray()
        val start = android.os.SystemClock.elapsedRealtime()
        var done = 0
        var stoppedAt = -1
        var why = ""
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i) ?: throw CmdError("bad_arguments", "Step $i is not an object.")
            val t = st.optString("tool")
            if (t !in STEP_TOOLS) throw CmdError("bad_arguments", "Step $i: $t can't be used in run_steps.")
            checkActive()
            if (android.os.SystemClock.elapsedRealtime() - start > STEPS_MAX_MS) { stoppedAt = i; why = "time_limit"; break }
            val a = st.optJSONObject("args") ?: JSONObject()
            try {
                val out = execute(id, t, a, ai, aiId)
                if (t == "wait_for_text" && !out.data.optBoolean("found")) throw CmdError("wait_timeout", "Expected text not found.")
                results.put(JSONObject().put("tool", t).put("ok", true).put("data", out.data))
                done++
            } catch (e: CmdError) {
                results.put(JSONObject().put("tool", t).put("ok", false)
                    .put("error", JSONObject().put("code", e.code).put("message", e.message)))
                if (stopOnError || e.code in setOf("denied_by_user", "approval_timeout", "mode_off", "cancelled", "phone_locked", "blocked_app", "blocked_field", "app_not_allowed", "view_only", "paused_by_user", "screen_changed_by_user", "wait_timeout")) {
                    stoppedAt = i; why = e.code; break
                }
            }
        }
        val o = JSONObject().put("done", done).put("total", steps.length()).put("results", results)
        if (stoppedAt >= 0) o.put("stopped_at", stoppedAt).put("reason", why)
        return Out(o)
    }

    /** Plain words for the island: what the AI is doing now. */
    private fun stepText(tool: String, args: JSONObject): String {
        args.optString("intent").trim().takeIf { it.isNotEmpty() }?.let { return it.take(90) }
        return when (tool) {
            "screenshot" -> "Looking at the screen"
            "get_screen" -> "Reading the screen"
            "list_apps" -> "Checking your apps"
            "wait_for_text" -> "Waiting for \"${args.optString("text").take(40)}\""
            else -> ImportantDetector.summary(tool, args)
        }
    }

    /** Title and detail rows for the Allow card. */
    private fun cardInfo(svc: PhoneAccessibilityService, tool: String, args: JSONObject, pkg: String?): Pair<String, List<Pair<String, String>>> {
        val rows = ArrayList<Pair<String, String>>()
        if (pkg != null && tool != "open_app" && tool != "open_url") rows.add("App" to DeviceInfo.appLabel(svc, pkg))
        val title = when (tool) {
            "type_text" -> { rows.add("Text" to args.optString("text").take(160)); "Type text" }
            "tap_text" -> { rows.add("Tap" to args.optString("text").take(80)); "Tap \"${args.optString("text").take(40)}\"" }
            "tap", "long_press" -> {
                val id = args.optString("element_id")
                val label = if (id.isNotEmpty()) try { ScreenReader.labelOf(ScreenReader.node(id)).take(80) } catch (e: Exception) { "" } else ""
                if (label.isNotBlank()) rows.add("Tap" to label)
                if (tool == "tap") "Tap ${if (label.isNotBlank()) "\"${label.take(40)}\"" else "on screen"}" else "Long press"
            }
            "open_app" -> { rows.add("Open" to args.optString("name").take(60)); "Open ${args.optString("name").take(40)}" }
            "open_url" -> { rows.add("Link" to args.optString("url").take(120)); "Open a link" }
            "press_key" -> "Press ${args.optString("key")}"
            else -> ImportantDetector.summary(tool, args)
        }
        args.optString("intent").trim().takeIf { it.isNotEmpty() }?.let { rows.add("Why" to it.take(160)) }
        return title to rows
    }

    private fun execute(id: String, tool: String, args: JSONObject, ai: String, aiId: String?): Out {
        if (tool !in ALL_TOOLS) throw CmdError("unknown_tool", "The phone app doesn't know $tool.")
        val app = App.instance
        if (tool == "device_status") return Out(DeviceInfo.status(app))
        // Gate every command, including wake and batched commands, before side effects.
        if (ModeManager.mode == Mode.OFF) throw CmdError("mode_off", "Control is off.")
        if (tool !in VIEW_TOOLS && tool != "finish_task" &&
            (ModeManager.mode != Mode.CONTROL || Prefs.aiMode(aiId) == "view"))
            throw CmdError("view_only", "Control is not authorized.")
        cmdSeq++
        lastCmdAt = android.os.SystemClock.elapsedRealtime()
        RelayService.activity()

        val mode = ModeManager.mode
        if (mode == Mode.OFF) throw CmdError("mode_off", "${Config.APP_NAME} is Off on the phone. Ask the user to switch on View only or Control.")
        AiSession.requireOwner(aiId)
        // Check that Accessibility really works (not only that it is "on"); repair it if we can.
        val health = A11yHealth.ensure(app)
        if (!health.usable) throw A11yHealth.error(health)
        val svc = PhoneAccessibilityService.instance ?: throw A11yHealth.error(A11yHealth.probe(app))
        // Task done: cursor, button and glow hide; Control stays on.
        if (tool == "finish_task") {
            if (Prefs.aiMode(aiId) == "view" || ModeManager.mode != Mode.CONTROL) throw CmdError("view_only", "Control is not authorized.")
            checkActive()
            return Out(AiSession.finish(svc, args.optString("summary").trim()))
        }
        // Waking works while locked; it never passes a secure lock (the user unlocks).
        if (tool == "wake_phone") { checkActive(); return Out(Waker.wake(svc, ai, args.optInt("wait_unlock_s", 30).coerceIn(0, 60))) }
        if (tool == "run_steps") return runSteps(id, args, ai, aiId)
        if (tool !in VIEW_TOOLS && mode != Mode.CONTROL) throw CmdError("view_only", "The phone is in View only mode. Ask the user to switch Control on.")
        val aiControl = Prefs.aiMode(aiId) != "view"
        if (tool !in VIEW_TOOLS && !aiControl) throw CmdError("view_only", "This AI is set to View only on the phone. Ask the user to change it in the app.")
        if (tool == "lock_phone") { checkActive(); return Out(Waker.lock(svc)) }
        if (tool == "keep_screen_on") { checkActive(); return Out(Waker.keepOn(args.optBoolean("on", true))) }
        // Control: the task gets its floating button and the touch shield; wait while paused / user has control.
        if (mode == Mode.CONTROL && aiControl) {
            AiSession.commandStarting(svc, ai, aiId)
            AiSession.awaitGo(id, { cancelled.contains(id) }, tool !in VIEW_TOOLS)
        }
        checkActive()
        if (DeviceInfo.isLocked(app)) throw CmdError("phone_locked",
            if (Prefs.allowWake) "The phone is locked. Call wake_phone and wait for the user to unlock it (the AI never unlocks)."
            else "The phone is locked. Ask the user to unlock it.")
        if (ApprovalOverlay.busy) throw CmdError("busy", "A popup is waiting for the user on the phone. Try again shortly.")

        val pkg = svc.currentPackage()
        val escapeKey = tool == "press_key" && args.optString("key") in setOf("back", "home")
        if (Prefs.isBlocked(pkg) && tool != "list_apps" && !escapeKey) {
            throw CmdError("blocked_app", "The app on screen is blocked for AI control (banking or payment). Only back/home work here.")
        }
        val freeTools = setOf("list_apps", "open_app")
        if (pkg.isNullOrBlank() && tool !in freeTools && !escapeKey) throw CmdError("app_not_allowed", "Unknown foreground app.")
        if (!Prefs.isAllowed(pkg) && tool !in freeTools && !escapeKey) {
            throw CmdError("app_not_allowed", "The app on screen is not in the user's allowed apps list. Use back/home or open an allowed app.")
        }

        Actions.aiName = ai
        if (mode == Mode.CONTROL && aiControl) {
            ActivityPill.step(ActivityPill.textFor(tool, args))
            TaskHistory.step(if (tool == "type_text") "" else args.optString("intent"))
        }
        if (tool != "device_status") CursorOverlay.present(ai)
        IslandOverlay.onCommand(ai, aiControl, stepText(tool, args), args.optString("next_step").take(90), tool !in VIEW_TOOLS)

        val reason = ImportantDetector.ask(svc, tool, args, pkg)
        if (reason != null) {
            RelayService.send(JSONObject().put("type", "progress").put("id", id).put("status", "awaiting_approval"))
            val (title, rows) = cardInfo(svc, tool, args, pkg)
            when (ApprovalOverlay.askImportant(ai, title, rows, reason, id)) {
                ApprovalOverlay.Answer.ALLOW -> Unit
                ApprovalOverlay.Answer.DENY -> throw CmdError("denied_by_user", "The user denied this on the phone. Don't retry unless they ask.")
                ApprovalOverlay.Answer.TIMEOUT -> throw CmdError("approval_timeout", "The user did not answer in ${Config.APPROVAL_SECONDS} seconds, so it was denied.")
                ApprovalOverlay.Answer.UNAVAILABLE -> throw CmdError("approval_unavailable", "The approval popup could not be shown, so it was not done.")
            }
            if (cancelled.contains(id)) throw CmdError("cancelled", "The command was cancelled.")
            if (ModeManager.mode != Mode.CONTROL) throw CmdError("mode_off", "Control was switched off.")
        }

        checkActive()
        // An approval is scoped to the screen/app the owner was shown.
        if (svc.currentPackage() != pkg) throw CmdError("screen_changed_by_user", "The foreground app changed. Read the screen again.")
        val record = mode == Mode.CONTROL && aiControl && tool in ACTION_TOOLS
        Actions.stepImportant = reason != null
        Actions.lastX = -1; Actions.lastY = -1; Actions.lastFix = ""
        val settle = if (tool in setOf("swipe", "scroll", "press_key", "long_press", "open_app", "open_url"))
            PhoneAccessibilityService.mark(pkg) else null
        val stepStart = android.os.SystemClock.elapsedRealtime()
        var stepOk = false
        val out = try { when (tool) {
            "screenshot" -> {
                CursorOverlay.setHiddenForShot(true)
                val shot = try {
                    Actions.screenshot(svc, args.optInt("max_size", 1080).coerceIn(320, 1600))
                } finally {
                    CursorOverlay.setHiddenForShot(false)
                }
                AiSession.screenRead()
                Out(shot.info, shot.b64)
            }
            "get_screen" -> Out(ScreenReader.read(svc, args.optBoolean("include_all", false), args.optString("mode", "compact"))).also { AiSession.screenRead() }
            "list_apps" -> Out(Actions.listApps(svc))
            "wait_for_text" -> Out(Actions.waitForText(svc, args) { cancelled.contains(id) || ModeManager.mode == Mode.OFF })
            "tap" -> Out(Actions.tap(svc, args))
            "tap_text" -> Out(Actions.tapText(svc, args))
            "long_press" -> Out(Actions.longPress(svc, args))
            "swipe" -> Out(Actions.swipeCmd(svc, args))
            "scroll" -> Out(Actions.scroll(svc, args))
            "type_text" -> Out(Actions.typeText(svc, args))
            "press_key" -> Out(Actions.pressKey(svc, args.getString("key")))
            "open_app" -> Out(Actions.openApp(svc, args.getString("name")))
            "open_url" -> Out(Actions.openUrl(svc, args.getString("url")))
            else -> throw CmdError("unknown_tool", tool)
        }.also { stepOk = true } } finally {
            if (record) {
                val text = if (tool == "type_text") "Type text"
                    else args.optString("intent").trim().ifEmpty { ImportantDetector.summary(tool, args) }
                TaskHistory.addStep(tool, text, Actions.lastX, Actions.lastY, stepOk,
                    android.os.SystemClock.elapsedRealtime() - stepStart, Actions.lastFix)?.let { StepShots.after(svc, it) }
            }
        }
        // Wait for the screen to react (next accessibility event, or 400 ms; 800 ms for opening an app).
        if (settle != null) PhoneAccessibilityService.waitChange(settle, if (tool == "open_app" || tool == "open_url") 800 else 400)
        if (reason != null && reason != ImportantDetector.MANUAL_REASON) IslandOverlay.onDone("Done · ${ImportantDetector.summary(tool, args).take(40)}")
        return out
    }
}

