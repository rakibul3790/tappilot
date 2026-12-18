package com.rakib.tappilot

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Point 8: small problems fix themselves. A tap that changed nothing is tried once more, and a
 * harmless popup ("Not now", "Skip") that covers the app is closed. Never presses Allow, OK,
 * Accept, Buy, Pay, Install, Delete or Grant, never touches permission, install, purchase or
 * system settings dialogs, and never acts in a blocked app.
 */
object AutoFix {
    private val SAFE = listOf(
        "not now", "skip", "no thanks", "no, thanks", "later", "maybe later", "close", "dismiss",
        "✕", "×", "x", "এখন না", "পরে", "বাদ দিন", "বন্ধ করুন", "বন্ধ", "এড়িয়ে যান",
    )
    private val DANGER = listOf(
        "allow", "accept", "agree", "buy", "pay", "purchase", "install", "delete", "grant", "subscribe",
        "permission", "password", "sign in", "log in", "payment", "remove", "uninstall", "reset",
        "অনুমতি", "কিনুন", "পেমেন্ট", "মুছুন", "ইনস্টল",
    )
    /** Dialogs that are never touched, and that make a tap behind them fail with blocked_by_dialog. */
    private val GUARDED = setOf(
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
    )
    private val NEVER = GUARDED + setOf("com.android.vending", "com.android.settings", "com.android.systemui")

    fun on() = Prefs.autoFix

    /** A permission or install dialog is on top of everything (and isn't the target itself). */
    fun guardedDialog(svc: PhoneAccessibilityService): String? {
        val wins = try { svc.windows } catch (e: Exception) { return null }
        val top = wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            .maxByOrNull { it.layer } ?: return null
        val pkg = top.root?.packageName?.toString() ?: return null
        return if (pkg in GUARDED) pkg else null
    }

    fun checkNotCovered(svc: PhoneAccessibilityService, targetPkg: String?) {
        val d = guardedDialog(svc) ?: return
        if (targetPkg != d) throw CmdError("blocked_by_dialog", "A permission or install dialog is on top of the screen. Only the user answers it; ask them.")
    }

    /**
     * If the top window of [appPkg] is a small popup with a harmless close button and no risky
     * words, press it. Returns the button's text, or null.
     */
    fun closePopup(svc: PhoneAccessibilityService, appPkg: String?): String? {
        if (!on() || appPkg == null || appPkg in NEVER || Prefs.isBlocked(appPkg) || appPkg == svc.packageName) return null
        val wins = try { svc.windows } catch (e: Exception) { return null }
        val top = wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer } ?: return null
        val root = top.root ?: return null
        if (root.packageName?.toString() != appPkg) return null
        val (sw, sh) = DeviceInfo.screenSize(svc)
        val wr = Rect(); top.getBoundsInScreen(wr)
        val small = wr.width().toLong() * wr.height() < sw.toLong() * sh * 0.85
        val nodes = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30 || nodes.size > 300) return
            if (n.isVisibleToUser) nodes.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        if (nodes.any { ScreenReader.isSensitive(it) }) return null
        val words = nodes.joinToString(" ") { ScreenReader.labelOf(it).lowercase() }
        if (DANGER.any { words.contains(it) }) return null
        // Full-screen windows count as popups only when they look like one (a few nodes, a close button).
        if (!small && nodes.size > 40) return null
        for (n in nodes) {
            val label = ScreenReader.labelOf(n).trim().lowercase()
            if (label.isEmpty() || label.length > 20) continue
            if (SAFE.none { it == label }) continue
            if (label == "x" && n.contentDescription == null) continue
            val target = ScreenReader.clickTarget(n) ?: continue
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                ActivityLog.add(Actions.aiName, "auto_fix", "Closed popup \"${ScreenReader.labelOf(n).take(30)}\"", ActivityLog.Result.OK)
                return ScreenReader.labelOf(n).take(30)
            }
        }
        return null
    }

    /**
     * Tap [n], then check the screen changed within 600 ms. If not (and auto fix is on and the step
     * is not important): close a harmless popup, then try once more the other way (gesture vs click).
     */
    fun tapChecked(svc: PhoneAccessibilityService, n: AccessibilityNodeInfo, important: Boolean): TapResult {
        val pkg = n.packageName?.toString()
        checkNotCovered(svc, pkg)
        val m = PhoneAccessibilityService.mark(pkg)
        val how = Actions.tapNode(svc, n)
        val recovered = ArrayList<String>()
        var changed = PhoneAccessibilityService.waitChange(m, if (on()) 600 else 400)
        if (changed || !on() || important) return TapResult(how, changed, recovered)
        val label = ScreenReader.labelOf(n)
        if (ImportantDetector.hit(label) != null || pkg == "com.android.systemui" || Prefs.isBlocked(pkg)) return TapResult(how, false, recovered)
        closePopup(svc, pkg)?.let {
            recovered.add("closed_popup:$it")
            Thread.sleep(250)
        }
        if (!n.refresh() || !n.isVisibleToUser) return TapResult(how, true, recovered)
        val m2 = PhoneAccessibilityService.mark(pkg)
        val r = Rect(); n.getBoundsInScreen(r)
        val again = if (how == "click" || recovered.isNotEmpty()) {
            if (recovered.isNotEmpty()) Actions.tapNode(svc, n).let { true }
            else Actions.tapPoint(svc, r.centerX(), r.centerY())
        } else {
            ScreenReader.clickTarget(n)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        if (again) {
            recovered.add("retap")
            ActivityLog.add(Actions.aiName, "auto_fix", "Tapped \"${label.take(30)}\" again", ActivityLog.Result.OK)
        }
        changed = again && PhoneAccessibilityService.waitChange(m2, 600)
        return TapResult(how, changed, recovered)
    }

    class TapResult(val method: String, val changed: Boolean, val recovered: List<String>)
}
