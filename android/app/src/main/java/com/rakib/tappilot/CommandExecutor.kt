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

    private val VIEW_TOOLS = setOf("device_status", "screenshot", "get_screen", "list_apps", "wait_for_text")
    private val ALL_TOOLS = VIEW_TOOLS + setOf("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "open_url")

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
        val id = msg.optString("id")
        val tool = msg.optString("tool")
        val args = msg.optJSONObject("args") ?: JSONObject()
        val ai = msg.optJSONObject("ai")?.optString("name")?.ifBlank { null } ?: "AI"
        val sentAt = msg.optLong("sent_at", 0)
        val ttl = msg.optLong("ttl_ms", 15_000)
        val serverNow = System.currentTimeMillis() + RelayService.serverOffsetMs

        var logResult = ActivityLog.Result.OK
        var detail = ImportantDetector.summary(tool, args)
        val result = JSONObject().put("type", "result").put("id", id)
        try {
            if (cancelled.remove(id)) throw CmdError("cancelled", "The command was cancelled.")
            if (sentAt > 0 && serverNow - sentAt > ttl) throw CmdError("expired", "The command arrived too late and was not run.")
            val out = execute(id, tool, args, ai)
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
        synchronized(recent) { recent[id] = result }
        cancelled.remove(id)
        RelayService.send(result)
        if (tool != "device_status") ActivityLog.add(ai, tool, detail, logResult)
    }

    private class Out(val data: JSONObject, val imageB64: String? = null)

    private fun execute(id: String, tool: String, args: JSONObject, ai: String): Out {
        if (tool !in ALL_TOOLS) throw CmdError("unknown_tool", "The phone app doesn't know $tool.")
        val app = App.instance
        if (tool == "device_status") return Out(DeviceInfo.status(app))

        val mode = ModeManager.mode
        if (mode == Mode.OFF) throw CmdError("mode_off", "${Config.APP_NAME} is Off on the phone. Ask the user to switch on View only or Control.")
        val svc = PhoneAccessibilityService.instance
            ?: throw CmdError("accessibility_off", "The ${Config.APP_NAME} Accessibility service is off. Ask the user to turn it on in the app.")
        if (tool !in VIEW_TOOLS && mode != Mode.CONTROL) throw CmdError("view_only", "The phone is in View only mode. Ask the user to switch Control on.")
        if (DeviceInfo.isLocked(app)) throw CmdError("phone_locked", "The phone is locked. Ask the user to unlock it.")
        if (ApprovalOverlay.busy) throw CmdError("busy", "A popup is waiting for the user on the phone. Try again shortly.")

        val pkg = svc.currentPackage()
        val escapeKey = tool == "press_key" && args.optString("key") in setOf("back", "home")
        if (Prefs.isBlocked(pkg) && tool != "list_apps" && !escapeKey) {
            throw CmdError("blocked_app", "The app on screen is blocked for AI control (banking or payment). Only back/home work here.")
        }

        val reason = ImportantDetector.reason(svc, tool, args, pkg)
        if (reason != null) {
            RelayService.send(JSONObject().put("type", "progress").put("id", id).put("status", "awaiting_approval"))
            when (ApprovalOverlay.askImportant(ai, ImportantDetector.summary(tool, args), args.optString("intent"), reason, id)) {
                ApprovalOverlay.Answer.ALLOW -> Unit
                ApprovalOverlay.Answer.DENY -> throw CmdError("denied_by_user", "The user denied this on the phone. Don't retry unless they ask.")
                ApprovalOverlay.Answer.TIMEOUT -> throw CmdError("approval_timeout", "The user did not answer in ${Config.APPROVAL_SECONDS} seconds, so it was denied.")
                ApprovalOverlay.Answer.UNAVAILABLE -> throw CmdError("approval_unavailable", "The approval popup could not be shown, so it was not done.")
            }
            if (cancelled.contains(id)) throw CmdError("cancelled", "The command was cancelled.")
            if (ModeManager.mode != Mode.CONTROL) throw CmdError("mode_off", "Control was switched off.")
        }

        return when (tool) {
            "screenshot" -> {
                val shot = Actions.screenshot(svc, args.optInt("max_size", 1024).coerceIn(320, 1600))
                Out(shot.info, shot.b64)
            }
            "get_screen" -> Out(ScreenReader.read(svc, args.optBoolean("include_all", false)))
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
        }
    }
}
