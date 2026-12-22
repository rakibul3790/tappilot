package com.rakib.tappilot

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import org.json.JSONObject

/** Plain settings. The device token is NOT here; it lives in SecureStore. */
object Prefs {
    private val sp: SharedPreferences
        get() = App.instance.getSharedPreferences("tappilot", Context.MODE_PRIVATE)

    var relayUrl: String
        get() = sp.getString("relay", "") ?: ""
        set(v) = sp.edit().putString("relay", v.trimEnd('/')).apply()

    var mcpUrl: String
        get() = sp.getString("mcp_url", "") ?: ""
        set(v) = sp.edit().putString("mcp_url", v).apply()

    var autoOffMinutes: Int
        get() = sp.getInt("auto_off2", 15).let { if (it in Config.AUTO_OFF_CHOICES) it else 15 }
        set(v) = sp.edit().putInt("auto_off2", v).apply()

    /** Where the floating AI button was left (screen px), -1 = default spot. */
    var bubbleX: Int
        get() = sp.getInt("bubble_x", -1)
        set(v) = sp.edit().putInt("bubble_x", v).apply()
    var bubbleY: Int
        get() = sp.getInt("bubble_y", -1)
        set(v) = sp.edit().putInt("bubble_y", v).apply()

    /** "system", "light" or "dark". */
    var theme: String
        get() = sp.getString("theme", "system") ?: "system"
        set(v) = sp.edit().putString("theme", v).apply()

    /** Dynamic Island style 1..7 (1 = Classic, the default). */
    var islandStyle: Int
        get() = sp.getInt("island_style", 1).coerceIn(1, ISLAND_STYLES)
        set(v) = sp.edit().putInt("island_style", v.coerceIn(1, ISLAND_STYLES)).apply()

    const val ISLAND_STYLES = 7

    var vibrate: Boolean
        get() = sp.getBoolean("vibrate", true)
        set(v) = sp.edit().putBoolean("vibrate", v).apply()

    /** When the AI must ask on the phone: "if_needed" (Important only, default), "manual" (every action), "bypass" (never). */
    var permissionMode: String
        get() = (sp.getString("perm_mode", "if_needed") ?: "if_needed").let { if (it in PERMISSION_MODES) it else "if_needed" }
        set(v) = sp.edit().putString("perm_mode", if (v in PERMISSION_MODES) v else "if_needed").apply()

    val PERMISSION_MODES = listOf("if_needed", "manual", "bypass")

    /** Cursor color: 0 = automatic (by AI), otherwise an ARGB color. */
    var cursorColor: Int
        get() = sp.getInt("cursor_color", 0)
        set(v) = sp.edit().putInt("cursor_color", v).apply()

    /** True when the user picked their own cursor picture (saved as files/cursor.png). */
    var customCursor: Boolean
        get() = sp.getBoolean("cursor_custom", false)
        set(v) = sp.edit().putBoolean("cursor_custom", v).apply()

    /** Soft light at the screen edges while the AI works. */
    var glowOn: Boolean
        get() = sp.getBoolean("glow_on", true)
        set(v) = sp.edit().putBoolean("glow_on", v).apply()

    /** Glow colour: 0 = AI colours (several, flowing), otherwise an ARGB colour. */
    var glowColor: Int
        get() = sp.getInt("glow_color", 0)
        set(v) = sp.edit().putInt("glow_color", v).apply()

    /** AI look set: "glass" (default), "minimal", "neon", "pastel". */
    /** Cursor glide: "smooth" (old, slower), "fast" (default), "instant" (no glide). */
    var cursorSpeed: String
        get() = (sp.getString("cursor_speed", "fast") ?: "fast").let { if (it in CURSOR_SPEEDS) it else "fast" }
        set(v) = sp.edit().putString("cursor_speed", if (v in CURSOR_SPEEDS) v else "fast").apply()
    val CURSOR_SPEEDS = listOf("smooth", "fast", "instant")

    /** Point 8: retry a tap that changed nothing and close harmless popups ("Not now"). */
    var autoFix: Boolean
        get() = sp.getBoolean("auto_fix", true)
        set(v) = sp.edit().putBoolean("auto_fix", v).apply()

    /** Point 7: the AI may wake the screen (default off). A secure lock is never passed; only the user unlocks. */
    var allowWake: Boolean
        get() = sp.getBoolean("allow_wake", false)
        set(v) = sp.edit().putBoolean("allow_wake", v).apply()

    /** Point 7: when waking, dismiss a swipe-only lock (no PIN). */
    var dismissSwipeLock: Boolean
        get() = sp.getBoolean("dismiss_swipe", true)
        set(v) = sp.edit().putBoolean("dismiss_swipe", v).apply()

    /** Point 9: small picture after each AI step, kept on this phone only. */
    var stepImages: Boolean
        get() = sp.getBoolean("step_images", true)
        set(v) = sp.edit().putBoolean("step_images", v).apply()

    /** Point 9: keep task history 1, 7 or 30 days. */
    var keepDays: Int
        get() = sp.getInt("keep_days", 7).let { if (it in KEEP_CHOICES) it else 7 }
        set(v) = sp.edit().putInt("keep_days", if (v in KEEP_CHOICES) v else 7).apply()
    val KEEP_CHOICES = listOf(1, 7, 30)

    /** Point 10: slower link check when nobody is using the AI. */
    var batterySaver: Boolean
        get() = sp.getBoolean("battery_saver", true)
        set(v) = sp.edit().putBoolean("battery_saver", v).apply()

    /** Point 11: AI may read notifications of the ticked apps (default off, no app ticked). */
    var notifOn: Boolean
        get() = sp.getBoolean("notif_on", false)
        set(v) = sp.edit().putBoolean("notif_on", v).apply()
    var notifApps: Set<String>
        get() = sp.getStringSet("notif_apps", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("notif_apps", v.toSet()).apply()

    /** Point 12: AI may read the clipboard (default off). Writing is always allowed in Control. */
    var clipRead: Boolean
        get() = sp.getBoolean("clip_read", false)
        set(v) = sp.edit().putBoolean("clip_read", v).apply()

    /** Point 13: AI may see photos and media files (default off) and never sees hidden albums. */
    var mediaOn: Boolean
        get() = sp.getBoolean("media_on", false)
        set(v) = sp.edit().putBoolean("media_on", v).apply()
    var hiddenAlbums: Set<String>
        get() = sp.getStringSet("hidden_albums", null)?.toSet() ?: setOf("Secure Folder")
        set(v) = sp.edit().putStringSet("hidden_albums", v.toSet()).apply()

    /** Point 15: schedules may wake the screen (also needs Allow AI to wake screen). */
    var scheduleWake: Boolean
        get() = sp.getBoolean("schedule_wake", true)
        set(v) = sp.edit().putBoolean("schedule_wake", v).apply()

    var themePack: String
        get() = sp.getString("theme_pack", "glass") ?: "glass"
        set(v) = sp.edit().putString("theme_pack", v).apply()

    /** Small text beside the round button: what the AI is doing now. */
    var activityText: Boolean
        get() = sp.getBoolean("activity_text", true)
        set(v) = sp.edit().putBoolean("activity_text", v).apply()

    /** Ring where the AI taps, line where it swipes or scrolls. */
    var touchEffects: Boolean
        get() = sp.getBoolean("touch_fx", true)
        set(v) = sp.edit().putBoolean("touch_fx", v).apply()

    var showCursor: Boolean
        get() = sp.getBoolean("cursor", true)
        set(v) = sp.edit().putBoolean("cursor", v).apply()

    /** "all" = every app except blocked ones, "pick" = only apps in [allowedApps]. */
    var appsMode: String
        get() = sp.getString("apps_mode", "all") ?: "all"
        set(v) = sp.edit().putString("apps_mode", v).apply()

    var allowedApps: Set<String>
        get() = sp.getStringSet("allowed", null)?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("allowed", v.toSet()).apply()

    var blockedApps: Set<String>
        get() = sp.getStringSet("blocked", null)?.toSet() ?: Config.DEFAULT_BLOCKED.toSet()
        set(v) = sp.edit().putStringSet("blocked", v.toSet()).apply()

    fun isBlocked(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        if (pkg == App.instance.packageName) return false
        if (pkg in blockedApps) return true
        val lower = pkg.lowercase()
        return Config.BLOCKED_PACKAGE_WORDS.any { lower.contains(it) }
    }

    @Volatile private var homePkg: String? = null

    /** Home screen app, so the AI can always get around even with "Only apps I pick". */
    private fun launcherPackage(): String? {
        homePkg?.let { return it }
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val p = try { App.instance.packageManager.resolveActivity(i, 0)?.activityInfo?.packageName } catch (e: Exception) { null }
        homePkg = p
        return p
    }

    /** False when "Only apps I pick" is on and this app was not picked. Blocked apps are checked separately. */
    fun isAllowed(pkg: String?): Boolean {
        if (appsMode != "pick") return true
        if (pkg.isNullOrEmpty()) return true
        if (pkg == App.instance.packageName) return true
        if (pkg in Config.ALWAYS_REACHABLE) return true
        if (pkg == launcherPackage()) return true
        return pkg in allowedApps
    }

    // ----- per-AI mode: ai id -> "view" or "control" -----
    private fun aiModes(): JSONObject = try { JSONObject(sp.getString("ai_modes", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    fun aiMode(aiId: String?): String {
        if (aiId.isNullOrEmpty()) return "control"
        return aiModes().optString(aiId, "control")
    }

    fun setAiMode(aiId: String, mode: String) {
        val o = aiModes()
        if (mode == "control") o.remove(aiId) else o.put(aiId, mode)
        sp.edit().putString("ai_modes", o.toString()).apply()
    }

    fun clearLink() {
        sp.edit().remove("mcp_url").remove("ai_modes").apply()
    }
}
