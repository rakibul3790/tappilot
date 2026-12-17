package com.rakib.tappilot

import android.content.Context
import android.content.SharedPreferences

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
        get() = sp.getInt("auto_off", 30)
        set(v) = sp.edit().putInt("auto_off", v).apply()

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

    fun clearLink() {
        sp.edit().remove("mcp_url").apply()
    }
}
