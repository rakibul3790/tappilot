package com.rakib.tappilot

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Decides when an action needs the user's OK on the phone. It is a best effort, not 100%:
 * the AI's own flag, words on the target button, words in the AI's reason, and risky apps.
 */
object ImportantDetector {
    private val ACTIONS = setOf("tap", "tap_text", "long_press", "type_text", "press_key", "swipe", "scroll", "open_app", "open_url")
    private val IN_APP_ACTIONS = setOf("tap", "tap_text", "long_press", "type_text", "press_key")
    private val camel = Regex("([a-z])([A-Z])")

    /** First Important word found in [text], or null. English words must stand alone (send_button ok, sender not). */
    fun hit(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val t = camel.replace(text, "$1 $2").lowercase()
        for (w in Config.IMPORTANT_WORDS) {
            val ascii = w.all { it.code < 128 }
            if (ascii) {
                if (Regex("(?<![a-z])" + Regex.escape(w) + "(?![a-z])").containsMatchIn(t)) return w
            } else if (t.contains(w)) return w
        }
        return null
    }

    private fun isSearchField(n: AccessibilityNodeInfo): Boolean {
        val hay = ((n.viewIdResourceName ?: "") + " " + (n.hintText ?: "") + " " + (n.contentDescription ?: "")).lowercase()
        return Config.SEARCH_FIELD_WORDS.any { hay.contains(it) }
    }

    const val MANUAL_REASON = "Manual mode: you approve every step."

    /** Reason to ask the user now, following the Permission setting. Null = go ahead. */
    fun ask(svc: PhoneAccessibilityService, tool: String, args: JSONObject, pkg: String?): String? =
        when (Prefs.permissionMode) {
            "bypass" -> null
            "manual" -> if (tool in ACTIONS) (reason(svc, tool, args, pkg) ?: MANUAL_REASON) else null
            else -> reason(svc, tool, args, pkg)
        }

    fun reason(svc: PhoneAccessibilityService, tool: String, args: JSONObject, pkg: String?): String? {
        if (tool !in ACTIONS) return null
        if (args.optBoolean("important", false)) return "The AI marked this as important."
        if (pkg != null && pkg in Config.IMPORTANT_PACKAGES && tool in IN_APP_ACTIONS) {
            return "This happens inside ${DeviceInfo.appLabel(svc, pkg)}."
        }
        when (tool) {
            "tap", "long_press" -> {
                val id = args.optString("element_id")
                val node = when {
                    id.isNotEmpty() -> try { ScreenReader.node(id) } catch (e: CmdError) { null }
                    args.has("x") && args.has("y") -> ScreenReader.nodeAt(svc, args.optInt("x"), args.optInt("y"))
                    else -> null
                }
                hit(ScreenReader.describe(node))?.let { return "The button says \"$it\"." }
            }
            "tap_text" -> hit(args.optString("text"))?.let { return "The button says \"$it\"." }
            "press_key" -> if (args.optString("key") == "enter") {
                val f = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (f == null || !isSearchField(f)) return "Enter may send or submit something."
            }
            "open_app" -> {
                val target = try { Actions.findApp(svc, args.optString("name")).pkg } catch (e: CmdError) { null }
                if (target != null && target in Config.IMPORTANT_PACKAGES) return "It opens ${DeviceInfo.appLabel(svc, target)}."
            }
        }
        hit(args.optString("intent"))?.let { return "The AI's reason mentions \"$it\"." }
        return null
    }

    /** Short plain description of the action for the popup. */
    fun summary(tool: String, args: JSONObject): String = when (tool) {
        "tap" -> if (args.optString("element_id").isNotEmpty()) "Tap an item on screen" else "Tap at ${args.optInt("x")}, ${args.optInt("y")}"
        "tap_text" -> "Tap \"${args.optString("text").take(60)}\""
        "long_press" -> "Long press an item"
        "type_text" -> "Type: \"${args.optString("text").take(80)}\""
        "press_key" -> "Press ${args.optString("key")}"
        "swipe" -> "Swipe on screen"
        "scroll" -> "Scroll ${args.optString("direction")}"
        "open_app" -> "Open ${args.optString("name").take(60)}"
        "open_url" -> "Open link ${args.optString("url").take(80)}"
        "read_notifications" -> "Read notifications"
        "reply_notification" -> "Reply to a notification"
        "dismiss_notification" -> "Clear a notification"
        "clipboard_get" -> "Read clipboard"
        "clipboard_set" -> "Copy text"
        "list_media" -> "Look at photo list"
        "get_media" -> "Look at a photo"
        "share_media" -> "Share photos or files"
        "macro_list" -> "List macros"
        "macro_run" -> "Run macro ${args.optString("name_or_id").take(40)}"
        "macro_save" -> "Save macro ${args.optString("name").take(40)}"
        "macro_delete" -> "Delete macro ${args.optString("name_or_id").take(40)}"
        "schedule_list" -> "List schedules"
        "schedule_create" -> "Add schedule for ${args.optString("macro").take(40)}"
        "schedule_delete" -> "Delete a schedule"
        else -> tool
    }
}
