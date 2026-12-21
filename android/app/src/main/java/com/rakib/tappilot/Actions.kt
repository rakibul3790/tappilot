package com.rakib.tappilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/** The things the AI can do. All run on the command thread, never the main thread. */
object Actions {
    /** Name of the AI whose command is running, for the on-screen cursor. */
    @Volatile
    var aiName = "AI"
    /** The running step was approved as Important: auto fix never taps it a second time. */
    @Volatile
    var stepImportant = false
    /** Where the last touch of this step landed (for the history replay), -1 = none. */
    @Volatile
    var lastX = -1
    @Volatile
    var lastY = -1
    private fun mark(x: Int, y: Int) { lastX = x; lastY = y }

    // ---------- visible cursor and feel ----------
    @Suppress("DEPRECATION")
    private fun buzz(svc: PhoneAccessibilityService) {
        if (!Prefs.vibrate) return
        try {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
                svc.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else svc.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        } catch (e: Exception) { }
    }

    /** Move the AI cursor to the point before touching it. Touches then pass through the island. */
    private fun touchStart(x: Int, y: Int) {
        mark(x, y)
        CursorOverlay.glideTo(x, y, aiName)
        IslandOverlay.passThrough(true)
    }

    private fun touchEnd(svc: PhoneAccessibilityService, x: Int, y: Int, long: Boolean, ok: Boolean) {
        IslandOverlay.passThrough(false)
        if (ok) {
            CursorOverlay.tapped(x, y, long)
            buzz(svc)
        }
    }

    // ---------- gestures ----------
    private fun gesture(svc: PhoneAccessibilityService, path: Path, durationMs: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000)))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        CommandExecutor.checkActive()
        val started = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }, null)
        if (!started) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun checkPoint(svc: PhoneAccessibilityService, x: Int, y: Int) {
        val (w, h) = DeviceInfo.screenSize(svc)
        if (x < 0 || y < 0 || x >= w || y >= h) throw CmdError("bad_arguments", "Point ($x, $y) is outside the screen ${w}x$h.")
        if (!ScreenReader.allowedPackage(svc, svc.currentPackage())) throw CmdError("app_not_allowed", "The screen is not available to AI.")
        val n = ScreenReader.nodeAt(svc, x, y)
        if (n == null) throw CmdError("app_not_allowed", "Unable to verify the target at this point.")
        ScreenReader.requireTarget(svc, n)
        if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "That point is a password or PIN field.")
    }

    fun tapPoint(svc: PhoneAccessibilityService, x: Int, y: Int, durationMs: Long = 60): Boolean {
        checkPoint(svc, x, y)
        touchStart(x, y)
        val long = durationMs > 400
        // Long press: the ring starts filling as the finger goes down and is full when it lifts.
        if (long) CursorOverlay.tapped(x, y, true, durationMs)
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        var ok = false
        try {
            ok = gesture(svc, p, durationMs)
        } finally {
            if (long) { IslandOverlay.passThrough(false); if (ok) buzz(svc) } else touchEnd(svc, x, y, false, ok)
        }
        return ok
    }

    private fun center(n: AccessibilityNodeInfo): Pair<Int, Int> {
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.centerX() to r.centerY()
    }

    fun tapNode(svc: PhoneAccessibilityService, n: AccessibilityNodeInfo): String {
        ScreenReader.requireTarget(svc, n)
        val target = ScreenReader.clickTarget(n)
        val (x, y) = center(n)
        if (target != null) {
            mark(x, y)
            CursorOverlay.glideTo(x, y, aiName)
            ScreenReader.requireTarget(svc, target)
            CommandExecutor.checkActive()
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                CursorOverlay.tapped(x, y)
                buzz(svc)
                return "click"
            }
        }
        if (!tapPoint(svc, x, y)) throw CmdError("failed", "The tap did not go through.")
        return "gesture"
    }

    fun tap(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val id = args.optString("element_id")
        if (id.isNotEmpty()) {
            val n = ScreenReader.node(id)
            val label = ScreenReader.labelOf(n).take(80)
            val r = AutoFix.tapChecked(svc, n, stepImportant)
            return withFix(JSONObject().put("tapped", id).put("label", label).put("method", r.method), r)
        }
        if (!args.has("x") || !args.has("y")) throw CmdError("bad_arguments", "Give element_id, or x and y.")
        val x = args.getInt("x"); val y = args.getInt("y")
        val pkg = ScreenReader.nodeAt(svc, x, y)?.packageName?.toString() ?: svc.currentPackage()
        AutoFix.checkNotCovered(svc, pkg)
        val m = PhoneAccessibilityService.mark(pkg)
        if (!tapPoint(svc, x, y)) throw CmdError("failed", "The tap did not go through.")
        return JSONObject().put("tapped", JSONArray().put(x).put(y)).put("method", "gesture")
            .put("changed", PhoneAccessibilityService.waitChange(m, 400))
    }

    fun tapText(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val text = args.getString("text")
        val matches = ScreenReader.findByText(svc, text)
        if (matches.isEmpty()) throw CmdError("not_found", "No visible text matching \"$text\".")
        val index = args.optInt("index", 0)
        if (index >= matches.size) throw CmdError("not_found", "Only ${matches.size} match(es) for \"$text\".")
        val n = matches[index]
        if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "That is a password or PIN field.")
        val label = ScreenReader.labelOf(n).take(80)
        val r = Rect(); n.getBoundsInScreen(r)
        val fix = AutoFix.tapChecked(svc, n, stepImportant)
        return withFix(JSONObject().put("tapped", label).put("matches", matches.size)
            .put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom)).put("method", fix.method), fix)
    }

    /** changed = the screen reacted; recovered = what auto fix did (retap, closed_popup:Not now). */
    private fun withFix(o: JSONObject, r: AutoFix.TapResult): JSONObject {
        o.put("changed", r.changed)
        if (r.recovered.isNotEmpty()) o.put("recovered", JSONArray(r.recovered))
        lastFix = r.recovered.joinToString(", ")
        return o
    }

    /** What auto fix did in the last tap (for the history), "" = nothing. */
    @Volatile
    var lastFix = ""


    fun longPress(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val dur = args.optInt("duration_ms", 800).toLong()
        val id = args.optString("element_id")
        if (id.isNotEmpty()) {
            val n = ScreenReader.node(id)
            var cur: AccessibilityNodeInfo? = n
            var hops = 0
            val (lx, ly) = center(n)
            mark(lx, ly)
            CursorOverlay.glideTo(lx, ly, aiName)
            while (cur != null && hops < 6) {
                ScreenReader.requireTarget(svc, cur)
                CommandExecutor.checkActive()
                if (cur.isLongClickable && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    CursorOverlay.tapped(lx, ly, true)
                    buzz(svc)
                    return JSONObject().put("long_pressed", id).put("method", "action")
                }
                cur = cur.parent; hops++
            }
            val (x, y) = center(n)
            if (!tapPoint(svc, x, y, dur)) throw CmdError("failed", "The long press did not go through.")
            return JSONObject().put("long_pressed", id).put("method", "gesture")
        }
        if (!args.has("x") || !args.has("y")) throw CmdError("bad_arguments", "Give element_id, or x and y.")
        val x = args.getInt("x"); val y = args.getInt("y")
        if (!tapPoint(svc, x, y, dur)) throw CmdError("failed", "The long press did not go through.")
        return JSONObject().put("long_pressed", JSONArray().put(x).put(y)).put("method", "gesture")
    }

    fun swipe(svc: PhoneAccessibilityService, x1: Int, y1: Int, x2: Int, y2: Int, dur: Long): Boolean {
        val (w, h) = DeviceInfo.screenSize(svc)
        checkPoint(svc, x1, y1); checkPoint(svc, x2, y2)
        val clampX = { v: Int -> v.coerceIn(0, w - 1).toFloat() }
        val clampY = { v: Int -> v.coerceIn(0, h - 1).toFloat() }
        val p = Path().apply { moveTo(clampX(x1), clampY(y1)); lineTo(clampX(x2), clampY(y2)) }
        touchStart(clampX(x1).toInt(), clampY(y1).toInt())
        CursorOverlay.swiped(clampX(x1).toInt(), clampY(y1).toInt(), clampX(x2).toInt(), clampY(y2).toInt(), dur)
        var ok = false
        try {
            ok = gesture(svc, p, dur)
        } finally {
            IslandOverlay.passThrough(false)
            if (ok) CursorOverlay.glideTo(clampX(x2).toInt(), clampY(y2).toInt(), aiName)
        }
        return ok
    }

    fun swipeCmd(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val ok = swipe(svc, args.getInt("x1"), args.getInt("y1"), args.getInt("x2"), args.getInt("y2"),
            args.optInt("duration_ms", 300).toLong())
        if (!ok) throw CmdError("failed", "The swipe did not go through.")
        return JSONObject().put("swiped", true)
    }

    fun scroll(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val dir = args.getString("direction")
        val forward = dir == "down" || dir == "right"
        val id = args.optString("element_id")
        val target: AccessibilityNodeInfo? = if (id.isNotEmpty()) {
            var cur: AccessibilityNodeInfo? = ScreenReader.node(id)
            var hops = 0
            while (cur != null && !cur.isScrollable && hops < 6) { cur = cur.parent; hops++ }
            cur
        } else {
            // biggest scrollable thing on screen
            val r = Rect()
            ScreenReader.allNodes(svc).filter { it.isScrollable }.maxByOrNull { it.getBoundsInScreen(r); r.width() * r.height() }
        }
        if (target != null) {
            val vertical = dir == "up" || dir == "down"
            val action = when {
                vertical && forward -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                vertical -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                forward -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            }
            ScreenReader.requireTarget(svc, target)
            scrollTrail(target, dir)
            CommandExecutor.checkActive()
            if (target.actionList.any { it.id == action.id } && target.performAction(action.id)) {
                return JSONObject().put("scrolled", dir).put("method", "action")
            }
            val generic = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            CommandExecutor.checkActive()
            if (target.performAction(generic)) return JSONObject().put("scrolled", dir).put("method", "action")
        }
        // Fallback: swipe in the middle of the screen (or the element).
        val (w, h) = DeviceInfo.screenSize(svc)
        val area = Rect(0, (h * 0.15).toInt(), w, (h * 0.85).toInt())
        target?.getBoundsInScreen(area)
        val cx = area.centerX(); val cy = area.centerY()
        val dy = (area.height() * 0.3).toInt(); val dx = (area.width() * 0.3).toInt()
        val ok = when (dir) {
            "down" -> swipe(svc, cx, cy + dy, cx, cy - dy, 350)
            "up" -> swipe(svc, cx, cy - dy, cx, cy + dy, 350)
            "right" -> swipe(svc, cx + dx, cy, cx - dx, cy, 350)
            else -> swipe(svc, cx - dx, cy, cx + dx, cy, 350)
        }
        if (!ok) throw CmdError("failed", "The scroll did not go through.")
        return JSONObject().put("scrolled", dir).put("method", "gesture")
    }

    /** Show which way a list moves: the line goes the way a finger would (scroll down = finger up). */
    private fun scrollTrail(target: AccessibilityNodeInfo, dir: String) {
        val r = Rect(); target.getBoundsInScreen(r)
        if (r.isEmpty) return
        val cx = r.centerX(); val cy = r.centerY()
        val dy = (r.height() * 0.25).toInt(); val dx = (r.width() * 0.25).toInt()
        when (dir) {
            "down" -> CursorOverlay.swiped(cx, cy + dy, cx, cy - dy, 320)
            "up" -> CursorOverlay.swiped(cx, cy - dy, cx, cy + dy, 320)
            "right" -> CursorOverlay.swiped(cx + dx, cy, cx - dx, cy, 320)
            else -> CursorOverlay.swiped(cx - dx, cy, cx + dx, cy, 320)
        }
    }

    fun typeText(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val text = args.getString("text")
        val clear = args.optBoolean("clear", false)
        val id = args.optString("element_id")
        val first: AccessibilityNodeInfo? = if (id.isNotEmpty()) ScreenReader.node(id) else svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        var n = first
        if (n != null && !n.isEditable) {
            // Tap it so the real input gets focus, then use the focused input.
            if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "Typing into password, PIN or OTP fields is not allowed.")
            tapNode(svc, n)
            n = waitFocus(svc, 400) ?: n
        }
        if (n == null) throw CmdError("no_input", "No text input is focused. Tap the input first or give its element_id.")
        if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "Typing into password, PIN or OTP fields is not allowed.")
        ScreenReader.requireTarget(svc, n)
        run {
            val gr = Rect(); n.getBoundsInScreen(gr)
            if (!gr.isEmpty) {
                mark(gr.centerX(), gr.centerY().coerceAtMost(gr.top + 200))
                CursorOverlay.glideTo(gr.centerX(), gr.centerY().coerceAtMost(gr.top + 200), aiName)
            }
        }

        if (n.isEditable) {
            val existing = if (n.isShowingHintText) "" else (n.text?.toString() ?: "")
            val newText = if (clear) text else existing + text
            val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText) }
            CommandExecutor.checkActive()
            if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) {
                // One quick check (most apps update at once), then one more a bit later.
                if (hasText(n, newText, 120) || hasText(n, newText, 180)) return typed(text, clear, "set_text")
                throw CmdError("unverified", "The editor accepted the input but could not verify it; read the screen before retrying.")
            }
        }
        // Some apps (like Samsung Notes) ignore set-text. Paste the text instead.
        // No clipboard fallback: never overwrite or clear the owner's clipboard.
        // Still nothing: a real finger tap on the input opens it properly (keyboard up), then try again.
        val r = Rect()
        n.getBoundsInScreen(r)
        val (sw, sh) = DeviceInfo.screenSize(svc)
        if (!r.isEmpty) {
            val tx = r.centerX().coerceIn(1, sw - 2)
            val ty = (r.top + (r.height() * 0.8f).toInt()).coerceIn(r.top + 1, minOf(r.bottom - 1, sh - 2))
            if (tapPoint(svc, tx, ty)) {
                val m = waitFocus(svc, 500, n) ?: n
                if (ScreenReader.isSensitive(m)) throw CmdError("blocked_field", "Typing into password, PIN or OTP fields is not allowed.")
                ScreenReader.requireTarget(svc, m)
                if (m.isEditable) {
                    m.refresh()
                    val existing = if (m.isShowingHintText) "" else (m.text?.toString() ?: "")
                    val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, if (clear) text else existing + text) }
                    CommandExecutor.checkActive()
                    if (m.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) {
                        val expected = if (clear) text else existing + text
                        if (hasText(m, expected, 120) || hasText(m, expected, 180)) return typed(text, clear, "tap_set_text")
                        throw CmdError("unverified", "Text could not be verified; read the screen before retrying.")
                    }
                }
                // Do not use the clipboard.
            }
        }
        throw CmdError("failed", "This input did not accept text.")
    }

    private fun hasText(n: AccessibilityNodeInfo, text: String, afterMs: Long): Boolean {
        Thread.sleep(afterMs)
        n.refresh()
        return (if (n.isShowingHintText) "" else n.text?.toString() ?: "") == text
    }

    /** Wait (up to [ms]) for an input to take focus; with [old] given, a different one. */
    private fun waitFocus(svc: PhoneAccessibilityService, ms: Long, old: AccessibilityNodeInfo? = null): AccessibilityNodeInfo? {
        val end = System.currentTimeMillis() + ms
        var f: AccessibilityNodeInfo? = null
        while (System.currentTimeMillis() < end) {
            f = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null && f.isEditable && (old == null || f != old)) return f
            Thread.sleep(50)
        }
        return f
    }

    private fun typed(text: String, clear: Boolean, how: String): JSONObject =
        JSONObject().put("typed", text.length).put("cleared", clear).put("method", how)

    private fun onMain(block: () -> Unit) {
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try { block() } finally { latch.countDown() }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun pressKey(svc: PhoneAccessibilityService, key: String): JSONObject {
        CommandExecutor.checkActive()
        val ok = when (key) {
            "back" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "notifications" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            "enter" -> {
                val f = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: throw CmdError("no_input", "No text input is focused, so Enter has nothing to submit.")
                ScreenReader.requireTarget(svc, f)
                CommandExecutor.checkActive()
                f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            else -> throw CmdError("bad_arguments", "Unknown key $key.")
        }
        if (!ok) throw CmdError("failed", "The phone did not accept the $key key.")
        return JSONObject().put("pressed", key)
    }

    // ---------- apps and links ----------
    data class AppEntry(val name: String, val pkg: String)

    @Suppress("DEPRECATION")
    fun launchableApps(svc: PhoneAccessibilityService): List<AppEntry> {
        val pm = svc.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(i, 0)
            .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.name.lowercase() }
    }

    fun listApps(svc: PhoneAccessibilityService): JSONObject {
        val arr = JSONArray()
        for (a in launchableApps(svc)) {
            if (a.pkg == svc.packageName) continue
            val o = JSONObject().put("name", a.name).put("package", a.pkg)
            if (Prefs.isBlocked(a.pkg)) o.put("blocked", true)
            else if (!Prefs.isAllowed(a.pkg)) o.put("allowed", false)
            arr.put(o)
        }
        return JSONObject().put("apps", arr).put("count", arr.length())
    }

    fun findApp(svc: PhoneAccessibilityService, name: String): AppEntry {
        val q = name.trim().lowercase()
        val apps = launchableApps(svc)
        return apps.firstOrNull { it.pkg.lowercase() == q }
            ?: apps.firstOrNull { it.name.lowercase() == q }
            ?: apps.firstOrNull { it.name.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.name.lowercase().contains(q) }
            ?: throw CmdError("not_found", "No app called \"$name\". Use list_apps to see names.")
    }

    fun openApp(svc: PhoneAccessibilityService, name: String): JSONObject {
        val app = findApp(svc, name)
        if (app.pkg == svc.packageName) throw CmdError("blocked_app", "The AI can't open ${Config.APP_NAME} itself.")
        if (Prefs.isBlocked(app.pkg)) throw CmdError("blocked_app", "${app.name} is blocked for AI control (banking or payment).")
        if (!Prefs.isAllowed(app.pkg)) throw CmdError("app_not_allowed", "${app.name} is not in the user's allowed apps list.")
        val launch = svc.packageManager.getLaunchIntentForPackage(app.pkg)
            ?: throw CmdError("failed", "${app.name} can't be opened.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        CommandExecutor.checkActive()
        svc.startActivity(launch)
        return JSONObject().put("opened", app.name).put("package", app.pkg)
    }

    fun openUrl(svc: PhoneAccessibilityService, url: String): JSONObject {
        val uri = Uri.parse(url.trim())
        if (uri.scheme != "https" && uri.scheme != "http") throw CmdError("bad_arguments", "Only http and https links can be opened.")
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val target = svc.packageManager.resolveActivity(i, 0)?.activityInfo?.packageName
        if (!ScreenReader.allowedPackage(svc, target)) throw CmdError("app_not_allowed", "The link target is not allowed.")
        CommandExecutor.checkActive()
        try {
            svc.startActivity(i)
        } catch (e: Exception) {
            throw CmdError("failed", "No app can open this link.")
        }
        return JSONObject().put("opened", uri.toString())
    }

    // ---------- waiting ----------
    fun waitForText(svc: PhoneAccessibilityService, args: JSONObject, cancelled: () -> Boolean): JSONObject {
        val q = args.getString("text").trim().lowercase()
        val gone = args.optBoolean("gone", false)
        val limit = args.optInt("timeout_s", 10).coerceIn(1, 30) * 1000L
        val start = System.currentTimeMillis()
        while (true) {
            if (cancelled()) throw CmdError("cancelled", "Cancelled.")
            CommandExecutor.checkActive()
            if (!ScreenReader.allowedPackage(svc, svc.currentPackage())) throw CmdError("app_not_allowed", "The screen is not available to AI.")
            val present = ScreenReader.screenText(svc).contains(q)
            if (present != gone) {
                return JSONObject().put("found", true).put("waited_ms", System.currentTimeMillis() - start)
            }
            if (System.currentTimeMillis() - start >= limit) {
                return JSONObject().put("found", false).put("waited_ms", System.currentTimeMillis() - start)
            }
            Thread.sleep(500)
        }
    }

    // ---------- screenshot ----------
    class Shot(val b64: String, val info: JSONObject)

    // Android allows about one screenshot per second; all shots (AI and step pictures) share this.
    private val shotLock = Any()
    @Volatile
    private var lastShotAt = 0L

    private fun grab(svc: PhoneAccessibilityService): Pair<Bitmap?, Int> = synchronized(shotLock) {
        val wait = 1000 - (android.os.SystemClock.elapsedRealtime() - lastShotAt)
        if (wait > 0) Thread.sleep(wait + 20)
        CommandExecutor.checkActive()
        if (!ScreenReader.mayCapture(svc)) return@synchronized null to -1
        try { grabNow(svc) } finally { lastShotAt = android.os.SystemClock.elapsedRealtime() }
    }

    /** Picture for the history (no cursor hiding). Null if not possible right now. */
    fun grabForThumb(svc: PhoneAccessibilityService): Bitmap? {
        if (android.os.SystemClock.elapsedRealtime() - lastShotAt < 1000) return null
        val bmp = grab(svc).first ?: return null
        if (!ScreenReader.mayCapture(svc)) { bmp.recycle(); return null }
        return bmp
    }

    private fun grabNow(svc: PhoneAccessibilityService): Pair<Bitmap?, Int> {
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        var err = 0
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val hb = result.hardwareBuffer
                try {
                    bmp = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    hb.close()
                }
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                err = errorCode
                latch.countDown()
            }
        })
        latch.await(5, TimeUnit.SECONDS)
        return bmp to err
    }

    fun screenshot(svc: PhoneAccessibilityService, maxSize: Int): Shot {
        if (!ScreenReader.mayCapture(svc)) throw CmdError("blocked_field", "Screenshot unavailable on this screen.")
        var (bmp, err) = grab(svc)
        if (bmp == null && err == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            // grab() waits for the rest of the one-second gap itself.
            val again = grab(svc)
            bmp = again.first; err = again.second
        }
        val full = bmp ?: throw CmdError("failed", "Could not take a screenshot (code $err).")
        try {
            CommandExecutor.checkActive()
            if (!ScreenReader.mayCapture(svc)) throw CmdError("blocked_field", "Screenshot unavailable on this screen.")
        } catch (e: Exception) { full.recycle(); throw e }
        // Do not associate separately requested screenshots with unrelated history steps.
        val longest = max(full.width, full.height)
        val scale = min(1.0, maxSize.toDouble() / longest)
        val out = if (scale < 1.0) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        val info = JSONObject()
            .put("width", out.width).put("height", out.height)
            .put("screen_width", full.width).put("screen_height", full.height)
            .put("scale", scale)
            .put("note", "For tap x/y in screen pixels, divide image x/y by scale.")
        if (out !== full) out.recycle()
        full.recycle()
        return Shot(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP), info)
    }
}

