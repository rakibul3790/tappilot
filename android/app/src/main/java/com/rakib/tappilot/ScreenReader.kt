package com.rakib.tappilot

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Reads the accessibility tree into a short element list with ids the AI can use. */
object ScreenReader {
    private val nodes = ConcurrentHashMap<String, AccessibilityNodeInfo>()
    private val revision = java.util.concurrent.atomic.AtomicLong()

    fun allowedPackage(svc: PhoneAccessibilityService, pkg: String?): Boolean =
        !pkg.isNullOrBlank() && pkg != svc.packageName && !Prefs.isBlocked(pkg) && Prefs.isAllowed(pkg)

    fun requireTarget(svc: PhoneAccessibilityService, n: AccessibilityNodeInfo) {
        if (!allowedPackage(svc, n.packageName?.toString())) throw CmdError("app_not_allowed", "This window is not available to AI.")
        if (isSensitive(n)) throw CmdError("blocked_field", "Sensitive fields are not available to AI.")
    }

    /** Full-display pixels cannot be safely filtered by accessibility tree. Fail closed. */
    fun mayCapture(svc: PhoneAccessibilityService): Boolean {
        if (ModeManager.mode == Mode.OFF || DeviceInfo.isLocked(svc) || ApprovalOverlay.busy) return false
        if (!allowedPackage(svc, svc.currentPackage())) return false
        return try {
            val windows = svc.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            if (windows.isEmpty()) return false
            var visited = 0
            fun safe(n: AccessibilityNodeInfo, depth: Int): Boolean {
                if (depth > 60 || ++visited > 5000) return false
                if (n.isVisibleToUser && isSensitive(n)) return false
                for (i in 0 until n.childCount) {
                    val child = n.getChild(i) ?: return false
                    if (!safe(child, depth + 1)) return false
                }
                return true
            }
            windows.all { w ->
                val root = w.root
                root != null && allowedPackage(svc, root.packageName?.toString()) && safe(root, 0)
            }
        } catch (e: Exception) { false }
    }

    /** Drop saved element ids (screen changed under us: lock, screen off, service restart). */
    fun forget() { nodes.clear(); cache = null }

    // Last read, reused for 300 ms if nothing on screen changed (saves a second walk of the tree).
    private class Cached(val key: String, val seq: Long, val at: Long, val json: JSONObject)
    @Volatile private var cache: Cached? = null

    /** compact (default): short keys, only what is useful to act on. full: every field. */
    fun read(svc: PhoneAccessibilityService, includeAll: Boolean, mode: String): JSONObject {
        val compact = mode != "full"
        val key = "$compact/$includeAll"
        val now = android.os.SystemClock.elapsedRealtime()
        val seq = PhoneAccessibilityService.eventSeq
        // Do not reuse screen content across mutable application permissions.
        val out = if (compact) readCompact(svc, includeAll) else read(svc, includeAll)
        cache = Cached(key, seq, now, out)
        return out
    }

    private fun readCompact(svc: PhoneAccessibilityService, includeAll: Boolean): JSONObject {
        nodes.clear()
        val readRevision = revision.incrementAndGet()
        val list = JSONArray()
        var count = 0
        var truncated = false
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (count >= Config.MAX_ELEMENTS) { truncated = true; return }
            if (depth > 60) return
            if (!n.isVisibleToUser) return
            val text = textOf(n)
            val desc = if (isSensitive(n)) "" else n.contentDescription?.toString()?.take(Config.MAX_TEXT) ?: ""
            val act = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            if (act || text.isNotEmpty() || desc.isNotEmpty() || includeAll) {
                n.getBoundsInScreen(rect)
                if (!rect.isEmpty || includeAll) {
                    val id = "e${readRevision}_$count"
                    count++
                    nodes[id] = n
                    val label = listOf(text, desc).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
                    val e = JSONObject().put("id", id)
                    if (label.isNotEmpty()) e.put("t", label)
                    e.put("b", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                    if (n.isClickable) e.put("c", 1)
                    if (n.isEditable) {
                        e.put("e", 1)
                        if (!isSensitive(n)) n.hintText?.let { if (label.isEmpty()) e.put("h", it.toString().take(60)) }
                        if (n.isFocused) e.put("f", 1)
                    }
                    if (n.isScrollable) e.put("s", 1)
                    if (n.isCheckable) e.put("k", if (n.isChecked) 1 else 0)
                    if (!n.isEnabled) e.put("off", 1)
                    if (isSensitive(n)) e.put("pw", 1)
                    list.put(e)
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        for (r in roots(svc)) walk(r, 0)
        val (w, h) = DeviceInfo.screenSize(svc)
        return JSONObject()
            .put("package", svc.currentPackage() ?: "")
            .put("screen", JSONArray().put(w).put(h))
            .put("keys", "t=text, b=bounds, c=clickable, e=editable, f=focused, s=scrollable, k=checked, h=hint, off=disabled, pw=password")
            .put("elements", list)
            .put("count", count)
            .put("truncated", truncated)
    }

    /** Roots of the windows the AI may see: apps, system UI and keyboard; never our own popups or blocked apps. */
    fun roots(svc: PhoneAccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val wins = try { svc.windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in wins.sortedByDescending { it.layer }) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            if (w.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) continue
            val root = w.root ?: continue
            val pkg = root.packageName?.toString()
            if (!allowedPackage(svc, pkg)) continue
            out.add(root)
        }
        if (out.isEmpty()) svc.rootInActiveWindow?.let {
            if (allowedPackage(svc, it.packageName?.toString())) out.add(it)
        }
        return out
    }

    fun isSensitive(n: AccessibilityNodeInfo): Boolean {
        if (n.isPassword) return true
        if (!n.isEditable) return false
        val hay = ((n.viewIdResourceName ?: "") + " " + (n.hintText ?: "")).lowercase()
        return Config.SENSITIVE_FIELD_WORDS.any { hay.contains(it) }
    }

    private fun shortClass(n: AccessibilityNodeInfo): String {
        val c = n.className?.toString() ?: return "view"
        return c.substringAfterLast('.')
    }

    private fun textOf(n: AccessibilityNodeInfo): String {
        if (isSensitive(n)) return "[hidden]"
        if (n.isEditable && n.isShowingHintText) return ""
        return n.text?.toString()?.take(Config.MAX_TEXT) ?: ""
    }

    fun read(svc: PhoneAccessibilityService, includeAll: Boolean): JSONObject {
        cache = null
        nodes.clear()
        val readRevision = revision.incrementAndGet()
        val list = JSONArray()
        var count = 0
        var truncated = false
        val rect = Rect()

        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (count >= Config.MAX_ELEMENTS) { truncated = true; return }
            if (depth > 60) return
            if (!n.isVisibleToUser) return
            val text = textOf(n)
            val desc = if (isSensitive(n)) "" else n.contentDescription?.toString()?.take(Config.MAX_TEXT) ?: ""
            val interesting = text.isNotEmpty() || desc.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable
            if (interesting || includeAll) {
                val id = "e${readRevision}_$count"
                count++
                nodes[id] = n
                n.getBoundsInScreen(rect)
                val e = JSONObject().put("id", id).put("type", shortClass(n))
                if (text.isNotEmpty()) e.put("text", text)
                if (desc.isNotEmpty()) e.put("desc", desc)
                if (n.isEditable && !isSensitive(n)) n.hintText?.let { e.put("hint", it.toString().take(80)) }
                n.viewIdResourceName?.let { e.put("res", it.substringAfter(":id/")) }
                e.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                if (n.isClickable) e.put("clickable", true)
                if (n.isLongClickable) e.put("long_clickable", true)
                if (n.isEditable) e.put("editable", true)
                if (n.isScrollable) e.put("scrollable", true)
                if (n.isCheckable) e.put("checked", n.isChecked)
                if (n.isFocused) e.put("focused", true)
                if (n.isSelected) e.put("selected", true)
                if (!n.isEnabled) e.put("enabled", false)
                if (isSensitive(n)) e.put("sensitive", true)
                list.put(e)
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }

        val rootsList = roots(svc)
        for (r in rootsList) walk(r, 0)
        val (w, h) = DeviceInfo.screenSize(svc)
        return JSONObject()
            .put("package", svc.currentPackage() ?: "")
            .put("screen", JSONObject().put("width", w).put("height", h))
            .put("elements", list)
            .put("count", count)
            .put("truncated", truncated)
    }

    /** Node for an id from the last get_screen, refreshed. */
    fun node(id: String): AccessibilityNodeInfo {
        val n = nodes[id] ?: throw CmdError("unknown_element", "No element $id. Call get_screen again.")
        if (!n.refresh() || !n.isVisibleToUser) throw CmdError("stale_element", "Element $id is no longer on screen. Call get_screen again.")
        val svc = PhoneAccessibilityService.instance ?: throw CmdError("unavailable", "Accessibility is disconnected.")
        requireTarget(svc, n)
        return n
    }

    /** Every visible node, top window first. */
    fun allNodes(svc: PhoneAccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 60 || out.size > 3000) return
            if (n.isVisibleToUser) out.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        for (r in roots(svc)) walk(r, 0)
        return out
    }

    fun labelOf(n: AccessibilityNodeInfo): String {
        if (isSensitive(n)) return ""
        val t = n.text?.toString() ?: ""
        return listOf(t, n.contentDescription?.toString() ?: "").filter { it.isNotBlank() }.joinToString(" ")
    }

    /** Text matches: exact first, then contains; clickable ones first inside each group. */
    fun findByText(svc: PhoneAccessibilityService, text: String): List<AccessibilityNodeInfo> {
        val q = text.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val all = allNodes(svc)
        val exact = all.filter { n ->
            val t = (if (isSensitive(n)) "" else n.text?.toString() ?: "").trim().lowercase()
            val d = (n.contentDescription?.toString() ?: "").trim().lowercase()
            t == q || d == q
        }
        val contains = all.filter { n -> n !in exact && labelOf(n).lowercase().contains(q) }
        fun clickableFirst(l: List<AccessibilityNodeInfo>) = l.sortedBy { if (clickTarget(it) != null) 0 else 1 }
        return clickableFirst(exact) + clickableFirst(contains)
    }

    fun clickTarget(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    /** Deepest visible node that contains the point. */
    fun nodeAt(svc: PhoneAccessibilityService, x: Int, y: Int): AccessibilityNodeInfo? {
        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        for (n in allNodes(svc)) {
            n.getBoundsInScreen(rect)
            if (rect.contains(x, y)) {
                val area = rect.width().toLong() * rect.height().toLong()
                if (area <= bestArea) { best = n; bestArea = area }
            }
        }
        return best
    }

    /** Words describing a node and its near children (used for the Important check). */
    fun describe(n: AccessibilityNodeInfo?): String {
        if (n == null) return ""
        val sb = StringBuilder()
        fun add(x: AccessibilityNodeInfo, depth: Int) {
            sb.append(' ').append(labelOf(x))
            x.viewIdResourceName?.let { sb.append(' ').append(it.substringAfter(":id/")) }
            if (depth < 2) for (i in 0 until x.childCount) x.getChild(i)?.let { add(it, depth + 1) }
        }
        add(n, 0)
        clickTarget(n)?.takeIf { it != n }?.let { sb.append(' ').append(labelOf(it)) }
        return sb.toString()
    }

    fun screenText(svc: PhoneAccessibilityService): String =
        allNodes(svc).joinToString("\n") { labelOf(it) }.lowercase()
}

