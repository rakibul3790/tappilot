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
    private val cancelled: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Points 11-15: tools that read or change phone data, not the screen. */
    private val DATA_VIEW = setOf("read_notifications", "clipboard_get", "list_media", "get_media", "macro_list", "schedule_list")
    private val DATA_ACT = setOf("reply_notification", "dismiss_notification", "clipboard_set", "share_media",
        "macro_save", "macro_delete", "schedule_create", "schedule_delete")
    /** Data tools that need an unlocked phone (they open something or show a card). */
    private val DATA_NEEDS_UNLOCK = setOf("clipboard_get", "reply_notification", "share_media", "macro_delete", "schedule_create")
    private val VIEW_TOOLS = setOf("device_status", "screenshot", "get_screen", "list_apps", "wait_for_text") + DATA_VIEW
    private val ACTION_TOOLS = setOf("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "open_url")
    private val ALL_TOOLS = VIEW_TOOLS + ACTION_TOOLS + DATA_ACT +
        setOf("finish_task", "run_steps", "wake_phone", "lock_phone", "keep_screen_on", "macro_run")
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
        exec.execute { run(msg) }
    }

    fun cancel(id: String) {
        cancelled.add(id)
        ApprovalOverlay.cancelFor(id)
    }

    /** Mode Off or link lost: the open popup is denied. */
    fun denyPending() {
        ApprovalOverlay.denyCommandPopup()
    }

    private fun run(msg: JSONObject) {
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
            if (cancelled.remove(id)) throw CmdError("cancelled", "The command was cancelled.")
            if (sentAt > 0 && serverNow - sentAt > ttl) throw CmdError("expired", "The command arrived too late and was not run.")
            val out = execute(id, tool, args, ai, aiId)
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
            if (cancelled.contains(id)) { stoppedAt = i; why = "cancelled"; break }
            if (android.os.SystemClock.elapsedRealtime() - start > STEPS_MAX_MS) { stoppedAt = i; why = "time_limit"; break }
            val a = st.optJSONObject("args") ?: JSONObject()
            try {
                val out = execute(id, t, a, ai, aiId)
                results.put(JSONObject().put("tool", t).put("ok", true).put("data", out.data))
                done++
            } catch (e: CmdError) {
                results.put(JSONObject().put("tool", t).put("ok", false)
                    .put("error", JSONObject().put("code", e.code).put("message", e.message)))
                if (stopOnError || e.code in setOf("denied_by_user", "approval_timeout", "mode_off", "cancelled", "phone_locked", "blocked_app")) {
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

    // ---------- point 14: how to repeat a step (for "Save as macro") ----------
    private fun cleanArgs(args: JSONObject, drop: Set<String> = emptySet()): JSONObject {
        val o = JSONObject()
        val skip = setOf("intent", "next_step", "important") + drop
        args.keys().forEach { k -> if (k !in skip) o.put(k, args.get(k)) }
        return o
    }

    /** Before the step: tap on an item with text becomes tap_text, so a macro survives layout moves. */
    private fun replayBefore(tool: String, args: JSONObject): JSONObject? = try {
        when (tool) {
            "tap", "long_press" -> {
                val eid = args.optString("element_id")
                val label = if (eid.isNotEmpty()) try { ScreenReader.labelOf(ScreenReader.node(eid)).trim() } catch (e: Exception) { "" } else ""
                if (tool == "tap" && label.isNotEmpty() && label.length <= 80)
                    JSONObject().put("tool", "tap_text").put("args", JSONObject().put("text", label))
                else JSONObject().put("tool", tool).put("args", cleanArgs(args, setOf("element_id"))).put("xy", true)
            }
            "type_text" -> JSONObject().put("tool", tool).put("args", cleanArgs(args, setOf("element_id")))
            "scroll" -> JSONObject().put("tool", tool).put("args", cleanArgs(args, setOf("element_id")))
            "swipe", "press_key", "open_app", "tap_text" -> JSONObject().put("tool", tool).put("args", cleanArgs(args))
            else -> null
        }
    } catch (e: Exception) { null }

    private fun replayAfter(r: JSONObject?): JSONObject? {
        if (r == null) return null
        if (r.optBoolean("xy")) {
            r.remove("xy")
            if (Actions.lastX < 0 || Actions.lastY < 0) return null
            r.getJSONObject("args").put("x", Actions.lastX).put("y", Actions.lastY)
        }
        return r
    }

    // ---------- points 11-15: phone data tools ----------
    private fun approve(id: String, ai: String, title: String, rows: List<Pair<String, String>>, reason: String,
                        thumbs: List<android.graphics.Bitmap> = emptyList()) {
        RelayService.send(JSONObject().put("type", "progress").put("id", id).put("status", "awaiting_approval"))
        when (ApprovalOverlay.askImportant(ai, title, rows, reason, id, thumbs)) {
            ApprovalOverlay.Answer.ALLOW -> Unit
            ApprovalOverlay.Answer.DENY -> throw CmdError("denied_by_user", "The user denied this on the phone. Don't retry unless they ask.")
            ApprovalOverlay.Answer.TIMEOUT -> throw CmdError("approval_timeout", "The user did not answer in ${Config.APPROVAL_SECONDS} seconds, so it was denied.")
            ApprovalOverlay.Answer.UNAVAILABLE -> throw CmdError("approval_unavailable", "The approval popup could not be shown, so it was not done.")
        }
        if (cancelled.contains(id)) throw CmdError("cancelled", "The command was cancelled.")
    }

    private fun strList(a: org.json.JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (a != null) for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out
    }

    private fun dataTool(svc: PhoneAccessibilityService, id: String, tool: String, args: JSONObject, ai: String): Out {
        if (tool in DATA_NEEDS_UNLOCK && DeviceInfo.isLocked(App.instance)) throw CmdError("phone_locked", "The phone is locked. Ask the user to unlock it.")
        if (ApprovalOverlay.busy && tool in DATA_NEEDS_UNLOCK) throw CmdError("busy", "A popup is waiting for the user on the phone. Try again shortly.")
        val why = args.optString("intent").trim().take(160)
        fun rows(vararg r: Pair<String, String>) = r.toList().filter { it.second.isNotBlank() } +
            (if (why.isNotEmpty()) listOf("Why" to why) else emptyList())
        val always = "Always asked for this kind of action."
        return when (tool) {
            "read_notifications" -> Out(NotifListener.read(args.optInt("since_min", 60).coerceIn(1, 1440),
                args.optString("app").ifBlank { null }, args.optInt("limit", 20).coerceIn(1, 50)))
            "reply_notification" -> {
                val e = NotifListener.find(args.optString("key"))
                if (!NotifListener.canReply(e)) throw CmdError("cant_reply", "This notification can't be replied to.")
                val text = args.optString("text").trim()
                if (text.isEmpty()) throw CmdError("bad_arguments", "text is empty.")
                approve(id, ai, "Reply in ${DeviceInfo.appLabel(svc, e.pkg)}",
                    rows("To" to e.title.take(60), "Reply" to text.take(300)), always)
                Out(NotifListener.reply(e, text))
            }
            "dismiss_notification" -> Out(NotifListener.dismiss(NotifListener.find(args.optString("key"))))
            "clipboard_get" -> Out(Clip.get(ai))
            "clipboard_set" -> Out(Clip.set(args.optString("text"), ai))
            "list_media" -> Out(Media.list(args.optString("type", "image"),
                if (args.has("since_days")) args.optInt("since_days").coerceIn(1, 3650) else null,
                args.optString("album").ifBlank { null }, args.optInt("limit", 20).coerceIn(1, 50)))
            "get_media" -> {
                val (info, b64) = Media.preview(args.optString("id"), args.optInt("max_size", 512).coerceIn(128, 1024))
                Out(info, b64)
            }
            "share_media" -> {
                val ids = strList(args.optJSONArray("ids"))
                val to = args.optString("to_package").ifBlank { null }
                val names = Media.checkShare(ids, to)
                val thumbs = ids.mapNotNull { try { Media.thumb(it, 160) } catch (e: Exception) { null } }
                approve(id, ai, "Share ${ids.size} item${if (ids.size > 1) "s" else ""}",
                    rows("To" to (to?.let { DeviceInfo.appLabel(svc, it) } ?: "Share sheet"),
                        "Files" to names.joinToString(", ").take(160), "Text" to args.optString("text").take(160)), always, thumbs)
                Out(Media.share(svc, ids, to, args.optString("text").ifBlank { null }))
            }
            "macro_list" -> Out(JSONObject().put("macros", org.json.JSONArray().apply { Macros.all().forEach { put(it.brief()) } }))
            "macro_save" -> {
                val steps = args.optJSONArray("steps") ?: throw CmdError("bad_arguments", "steps must be a list.")
                val m = Macros.save(args.optString("name"), strList(args.optJSONArray("phrases")), steps, args.optBoolean("ask_before_run", false))
                IslandOverlay.onDone("New macro saved · ${m.name.take(30)}")
                Out(m.brief())
            }
            "macro_delete" -> {
                val m = Macros.find(args.optString("name_or_id")) ?: throw CmdError("not_found", "No macro with that name.")
                approve(id, ai, "Delete macro \"${m.name.take(40)}\"", rows("Steps" to m.steps.length().toString()), always)
                Macros.delete(m.id)
                Out(JSONObject().put("ok", true))
            }
            "schedule_list" -> Out(JSONObject().put("schedules", org.json.JSONArray().apply { Schedules.all().forEach { put(it.brief()) } }))
            "schedule_create" -> {
                val m = Macros.find(args.optString("macro")) ?: throw CmdError("not_found", "No macro with that name. Save it first with macro_save.")
                val (h, mi) = Schedules.parseTime(args.optString("time"))
                val days = if (args.optBoolean("daily", false)) Schedules.DAYS else strList(args.optJSONArray("days"))
                val date = args.optString("date")
                if (days.isEmpty() && date.isBlank()) throw CmdError("bad_arguments", "Give days, daily=true, or a date YYYY-MM-DD.")
                if (Schedules.all().size >= Schedules.MAX) throw CmdError("limit", "There are already ${Schedules.MAX} schedules.")
                val when_ = if (days.isEmpty()) date else if (days.size == 7) "Every day" else days.joinToString(", ")
                approve(id, ai, "Run \"${m.name.take(40)}\" at %02d:%02d".format(h, mi), rows("When" to when_), always)
                Out(Schedules.create(m.id, h, mi, days, date).brief())
            }
            "schedule_delete" -> {
                val sc = Schedules.get(args.optString("id")) ?: throw CmdError("not_found", "No schedule with that id.")
                Schedules.delete(sc.id)
                Out(JSONObject().put("ok", true))
            }
            else -> throw CmdError("unknown_tool", tool)
        }
    }

    // ---------- point 14/15: running a macro ----------
    @Volatile private var localRunId: String? = null
    private const val MACRO_MAX_MS = 280_000L

    private fun runMacro(id: String, m: Macros.Macro, ai: String, aiId: String?, local: Boolean): Out {
        if (m.askBeforeRun) {
            if (DeviceInfo.isLocked(App.instance)) throw CmdError("phone_locked", "The phone is locked.")
            approve(id, ai, "Run macro \"${m.name.take(40)}\"", listOf("Steps" to m.steps.length().toString()), "This macro asks before it runs.")
        }
        val start = android.os.SystemClock.elapsedRealtime()
        val results = org.json.JSONArray()
        var done = 0
        var failedAt = -1
        var why = ""
        for (i in 0 until m.steps.length()) {
            val st = m.steps.optJSONObject(i) ?: continue
            val t = st.optString("tool")
            if (cancelled.contains(id)) { failedAt = i; why = "stopped"; break }
            if (android.os.SystemClock.elapsedRealtime() - start > MACRO_MAX_MS) { failedAt = i; why = "time_limit"; break }
            if (t !in Macros.STEP_TOOLS) { failedAt = i; why = "bad_step"; break }
            val a = JSONObject((st.optJSONObject("args") ?: JSONObject()).toString())
            if (!a.has("intent")) a.put("intent", "${m.name.take(40)} · step ${i + 1}")
            try {
                execute(id, t, a, ai, aiId)
                results.put(JSONObject().put("tool", t).put("ok", true))
                done++
                // Give the app a moment, like a person would, before the next step.
                if (t == "tap" || t == "tap_text") Thread.sleep(250)
            } catch (e: CmdError) {
                results.put(JSONObject().put("tool", t).put("ok", false).put("error", JSONObject().put("code", e.code).put("message", e.message)))
                failedAt = i; why = e.code; break
            }
        }
        val result = if (failedAt < 0) "Done" else "Stopped at step ${failedAt + 1} ($why)"
        Macros.ran(m, result)
        val o = JSONObject().put("macro", m.name).put("done", failedAt < 0).put("steps_done", done)
            .put("total", m.steps.length()).put("results", results)
        if (failedAt >= 0) o.put("failed_step", failedAt).put("reason", why)
        return Out(o)
    }

    /** Run a macro from the app (Run button). Mode must be Control. */
    fun runLocal(macroId: String, onEnd: (String) -> Unit = {}) {
        exec.execute {
            val m = Macros.find(macroId) ?: return@execute onEnd("Macro not found")
            onEnd(localRun(m, "Macro"))
        }
    }

    /** Run a scheduled macro. Wakes the screen if allowed; with a PIN lock the user has 5 minutes to unlock. */
    fun runSchedule(sc: Schedules.Sched) {
        exec.execute {
            val m = Macros.find(sc.macroId)
            val res = when {
                !sc.enabled -> return@execute
                m == null -> "Skipped, macro deleted"
                else -> scheduled(m)
            }
            Schedules.finished(sc, res)
            Schedules.showDone(App.instance, m?.name ?: "Schedule", res)
            ActivityLog.add("Schedule", "schedule", "${m?.name ?: "?"}: $res",
                if (res == "Done") ActivityLog.Result.OK else ActivityLog.Result.FAILED)
        }
    }

    private fun scheduled(m: Macros.Macro): String {
        val app = App.instance
        if (ModeManager.mode != Mode.CONTROL) return "Skipped, ${Config.APP_NAME} was not in Control"
        val svc = PhoneAccessibilityService.instance ?: return "Skipped, Accessibility is off"
        if (!DeviceInfo.screenOn(app) || DeviceInfo.isLocked(app)) {
            if (!Prefs.allowWake || !Prefs.scheduleWake) return "Skipped, phone locked"
            val until = android.os.SystemClock.elapsedRealtime() + 5 * 60_000L
            while (android.os.SystemClock.elapsedRealtime() < until) {
                try { Waker.wake(svc, "Schedule: ${m.name.take(24)}", 60) } catch (e: CmdError) { return "Skipped, phone locked" }
                if (DeviceInfo.screenOn(app) && !DeviceInfo.isLocked(app)) break
            }
            if (DeviceInfo.isLocked(app)) { WakeActivity.closeAll(); return "Skipped, phone locked" }
        }
        return localRun(m, "Schedule")
    }

    private fun localRun(m: Macros.Macro, who: String): String {
        val app = App.instance
        if (ModeManager.mode != Mode.CONTROL) return "Turn on Control first"
        val svc = PhoneAccessibilityService.instance ?: return "Accessibility is off"
        val id = "local-" + java.util.UUID.randomUUID().toString().take(8)
        localRunId = id
        Schedules.showRunning(app, m.name)
        val res = try {
            val out = runMacro(id, m, who, null, local = true).data
            if (out.optBoolean("done")) "Done" else "Stopped at step ${out.optInt("failed_step") + 1} (${out.optString("reason")})"
        } catch (e: CmdError) {
            e.code
        } catch (e: Exception) {
            "failed"
        } finally {
            localRunId = null
            cancelled.remove(id)
            IslandOverlay.onCommandEnd()
            CursorOverlay.idle()
            try { AiSession.finish(svc, "${m.name}: done") } catch (e: Exception) { }
        }
        return res
    }

    /** Stop on the Running notification. */
    fun stopLocal() {
        localRunId?.let { cancel(it) }
    }

    private fun execute(id: String, tool: String, args: JSONObject, ai: String, aiId: String?): Out {
        if (tool !in ALL_TOOLS) throw CmdError("unknown_tool", "The phone app doesn't know $tool.")
        val app = App.instance
        if (tool == "device_status") return Out(DeviceInfo.status(app))
        cmdSeq++
        lastCmdAt = android.os.SystemClock.elapsedRealtime()
        RelayService.activity()

        val mode = ModeManager.mode
        if (mode == Mode.OFF) throw CmdError("mode_off", "${Config.APP_NAME} is Off on the phone. Ask the user to switch on View only or Control.")
        // Check that Accessibility really works (not only that it is "on"); repair it if we can.
        val health = A11yHealth.ensure(app)
        if (!health.usable) throw A11yHealth.error(health)
        val svc = PhoneAccessibilityService.instance ?: throw A11yHealth.error(A11yHealth.probe(app))
        // Task done: cursor, button and glow hide; Control stays on.
        if (tool == "finish_task") return Out(AiSession.finish(svc, args.optString("summary").trim()))
        // Waking works while locked; it never passes a secure lock (the user unlocks).
        if (tool == "wake_phone") return Out(Waker.wake(svc, ai, args.optInt("wait_unlock_s", 30).coerceIn(0, 60)))
        if (tool == "run_steps") return runSteps(id, args, ai, aiId)
        if (tool !in VIEW_TOOLS && mode != Mode.CONTROL) throw CmdError("view_only", "The phone is in View only mode. Ask the user to switch Control on.")
        val aiControl = Prefs.aiMode(aiId) != "view"
        if (tool !in VIEW_TOOLS && !aiControl) throw CmdError("view_only", "This AI is set to View only on the phone. Ask the user to change it in the app.")
        if (tool == "lock_phone") return Out(Waker.lock(svc))
        if (tool == "keep_screen_on") return Out(Waker.keepOn(args.optBoolean("on", true)))
        if (tool in DATA_VIEW || tool in DATA_ACT) return dataTool(svc, id, tool, args, ai)
        if (tool == "macro_run") {
            val m = Macros.find(args.optString("name_or_id")) ?: throw CmdError("not_found", "No macro with that name. Call macro_list.")
            return runMacro(id, m, ai, aiId, local = false)
        }
        // Control: the task gets its floating button and the touch shield; wait while paused / user has control.
        if (mode == Mode.CONTROL && aiControl) {
            AiSession.commandStarting(svc, ai)
            AiSession.awaitGo(id, { cancelled.contains(id) }, tool !in VIEW_TOOLS)
        }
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

        val record = mode == Mode.CONTROL && aiControl && tool in ACTION_TOOLS
        Actions.stepImportant = reason != null
        Actions.lastX = -1; Actions.lastY = -1; Actions.lastFix = ""
        val settle = if (tool in setOf("swipe", "scroll", "press_key", "long_press", "open_app", "open_url"))
            PhoneAccessibilityService.mark(pkg) else null
        val stepStart = android.os.SystemClock.elapsedRealtime()
        var stepOk = false
        val replayBase = if (record) replayBefore(tool, args) else null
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
                val text = if (tool == "type_text") args.optString("intent").trim().ifEmpty { "Type text" }
                    else args.optString("intent").trim().ifEmpty { ImportantDetector.summary(tool, args) }
                TaskHistory.addStep(tool, text, Actions.lastX, Actions.lastY, stepOk,
                    android.os.SystemClock.elapsedRealtime() - stepStart, Actions.lastFix, replayAfter(replayBase))
                    ?.let { StepShots.after(svc, it) }
            }
        }
        // Wait for the screen to react (next accessibility event, or 400 ms; 800 ms for opening an app).
        if (settle != null) PhoneAccessibilityService.waitChange(settle, if (tool == "open_app" || tool == "open_url") 800 else 400)
        if (reason != null && reason != ImportantDetector.MANUAL_REASON) IslandOverlay.onDone("Done · ${ImportantDetector.summary(tool, args).take(40)}")
        return out
    }
}
