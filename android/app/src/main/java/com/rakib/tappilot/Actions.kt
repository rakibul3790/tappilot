package com.rakib.tappilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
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

    // ---------- gestures ----------
    private fun gesture(svc: PhoneAccessibilityService, path: Path, durationMs: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000)))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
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
        val n = ScreenReader.nodeAt(svc, x, y)
        if (n != null && ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "That point is a password or PIN field.")
    }

    fun tapPoint(svc: PhoneAccessibilityService, x: Int, y: Int, durationMs: Long = 60): Boolean {
        checkPoint(svc, x, y)
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return gesture(svc, p, durationMs)
    }

    private fun center(n: AccessibilityNodeInfo): Pair<Int, Int> {
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.centerX() to r.centerY()
    }

    fun tapNode(svc: PhoneAccessibilityService, n: AccessibilityNodeInfo): String {
        val target = ScreenReader.clickTarget(n)
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "click"
        val (x, y) = center(n)
        if (!tapPoint(svc, x, y)) throw CmdError("failed", "The tap did not go through.")
        return "gesture"
    }

    fun tap(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val id = args.optString("element_id")
        if (id.isNotEmpty()) {
            val n = ScreenReader.node(id)
            val how = tapNode(svc, n)
            return JSONObject().put("tapped", id).put("label", ScreenReader.labelOf(n).take(80)).put("method", how)
        }
        if (!args.has("x") || !args.has("y")) throw CmdError("bad_arguments", "Give element_id, or x and y.")
        val x = args.getInt("x"); val y = args.getInt("y")
        if (!tapPoint(svc, x, y)) throw CmdError("failed", "The tap did not go through.")
        return JSONObject().put("tapped", JSONArray().put(x).put(y)).put("method", "gesture")
    }

    fun tapText(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val text = args.getString("text")
        val matches = ScreenReader.findByText(svc, text)
        if (matches.isEmpty()) throw CmdError("not_found", "No visible text matching \"$text\".")
        val index = args.optInt("index", 0)
        if (index >= matches.size) throw CmdError("not_found", "Only ${matches.size} match(es) for \"$text\".")
        val n = matches[index]
        if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "That is a password or PIN field.")
        val how = tapNode(svc, n)
        val r = Rect(); n.getBoundsInScreen(r)
        return JSONObject().put("tapped", ScreenReader.labelOf(n).take(80)).put("matches", matches.size)
            .put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom)).put("method", how)
    }

    fun longPress(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val dur = args.optInt("duration_ms", 800).toLong()
        val id = args.optString("element_id")
        if (id.isNotEmpty()) {
            val n = ScreenReader.node(id)
            var cur: AccessibilityNodeInfo? = n
            var hops = 0
            while (cur != null && hops < 6) {
                if (cur.isLongClickable && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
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
        val clampX = { v: Int -> v.coerceIn(0, w - 1).toFloat() }
        val clampY = { v: Int -> v.coerceIn(0, h - 1).toFloat() }
        val p = Path().apply { moveTo(clampX(x1), clampY(y1)); lineTo(clampX(x2), clampY(y2)) }
        return gesture(svc, p, dur)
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
            if (target.actionList.any { it.id == action.id } && target.performAction(action.id)) {
                return JSONObject().put("scrolled", dir).put("method", "action")
            }
            val generic = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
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

    fun typeText(svc: PhoneAccessibilityService, args: JSONObject): JSONObject {
        val text = args.getString("text")
        val id = args.optString("element_id")
        var n: AccessibilityNodeInfo? = if (id.isNotEmpty()) ScreenReader.node(id) else svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (n != null && !n.isEditable) {
            // Tap it so the real input gets focus, then use the focused input.
            if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "Typing into password, PIN or OTP fields is not allowed.")
            tapNode(svc, n)
            Thread.sleep(350)
            n = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (n == null || !n.isEditable) throw CmdError("no_input", "No text input is focused. Tap the input first or give its element_id.")
        if (ScreenReader.isSensitive(n)) throw CmdError("blocked_field", "Typing into password, PIN or OTP fields is not allowed.")
        if (Prefs.isBlocked(n.packageName?.toString())) throw CmdError("blocked_app", "This app is blocked for AI control.")
        val existing = if (n.isShowingHintText) "" else (n.text?.toString() ?: "")
        val newText = if (args.optBoolean("clear", false)) text else existing + text
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) throw CmdError("failed", "This input did not accept text.")
        return JSONObject().put("typed", text.length).put("cleared", args.optBoolean("clear", false))
    }

    fun pressKey(svc: PhoneAccessibilityService, key: String): JSONObject {
        val ok = when (key) {
            "back" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "notifications" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            "enter" -> {
                val f = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: throw CmdError("no_input", "No text input is focused, so Enter has nothing to submit.")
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
        val launch = svc.packageManager.getLaunchIntentForPackage(app.pkg)
            ?: throw CmdError("failed", "${app.name} can't be opened.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        svc.startActivity(launch)
        return JSONObject().put("opened", app.name).put("package", app.pkg)
    }

    fun openUrl(svc: PhoneAccessibilityService, url: String): JSONObject {
        val uri = Uri.parse(url.trim())
        if (uri.scheme != "https" && uri.scheme != "http") throw CmdError("bad_arguments", "Only http and https links can be opened.")
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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

    private fun grab(svc: PhoneAccessibilityService): Pair<Bitmap?, Int> {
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
        var (bmp, err) = grab(svc)
        if (bmp == null && err == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            Thread.sleep(1100)
            val again = grab(svc)
            bmp = again.first; err = again.second
        }
        val full = bmp ?: throw CmdError("failed", "Could not take a screenshot (code $err).")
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
