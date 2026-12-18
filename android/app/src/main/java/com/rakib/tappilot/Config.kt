package com.rakib.tappilot

/** Fixed settings. The app name and relay default come from app/build.gradle.kts (one place). */
object Config {
    val APP_NAME: String = BuildConfig.APP_NAME
    val DEFAULT_RELAY: String = BuildConfig.DEFAULT_RELAY
    val VERSION: String = BuildConfig.VERSION_NAME

    const val APPROVAL_SECONDS = 45
    const val RECENT_IDS = 100
    const val MAX_ELEMENTS = 400
    const val MAX_TEXT = 300

    /** Apps where TapPilot never reads or acts (user can edit this list in Settings). */
    val DEFAULT_BLOCKED = listOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.mbs.apps.main",
        "com.google.android.apps.walletnfcrel",
        "com.paypal.android.p2pmobile",
    )

    /** Any package containing one of these words is blocked too. */
    val BLOCKED_PACKAGE_WORDS = listOf("bank")

    /** Words on a button or in the AI's intent that make an action Important (popup every time). */
    val IMPORTANT_WORDS = listOf(
        "send", "post", "share", "upload", "delete", "remove", "uninstall", "install", "buy", "pay",
        "order", "checkout", "purchase", "subscribe", "confirm", "transfer", "submit", "publish", "reply",
        "পাঠান", "পাঠাও", "মুছুন", "মুছে", "ডিলিট", "কিনুন", "কিনুন", "পেমেন্ট", "অর্ডার", "শেয়ার", "আপলোড", "নিশ্চিত",
    )

    /** Every action inside these apps is Important. */
    val IMPORTANT_PACKAGES = listOf(
        "com.android.vending",
        "com.android.settings",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
    )

    /** Input fields whose id or hint contains one of these are treated like password fields. */
    val SENSITIVE_FIELD_WORDS = listOf(
        "password", "passwd", "passcode", "otp", "pin", "cvv", "cvc", "one-time", "one_time",
        "verification", "পাসওয়ার্ড", "পিন",
    )

    /** Enter in these fields is a search, not a send. */
    val SEARCH_FIELD_WORDS = listOf("search", "url", "address", "query", "find", "খুঁজ")

    /** Minutes; 0 = never. */
    val AUTO_OFF_CHOICES = listOf(5, 15, 30, 60, 120, 240, 0)

    /** AI task (bubble + touch shield): ends by itself after this long without a command. */
    const val SESSION_IDLE_MS = 120_000L
    /** A pause or "Take control" this long without anything happening ends the task. */
    const val SESSION_PAUSE_MAX_MS = 5 * 60_000L
    const val SESSION_USER_MAX_MS = 10 * 60_000L
    /** How long one AI command waits while paused / user has control before it answers "paused". */
    const val PAUSE_WAIT_MS = 50_000L

    /** Always reachable with "Only apps I pick" so the AI can move around (status bar, keyboard). */
    val ALWAYS_REACHABLE = listOf("com.android.systemui", "com.samsung.android.honeyboard", "com.google.android.inputmethod.latin")

    /** How long the island stays open after the last command. */
    const val ISLAND_IDLE_MS = 6000L
}
