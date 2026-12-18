package com.rakib.tappilot

import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.util.concurrent.Executors

/**
 * Point 9: a small picture of the screen after each AI step, for the history replay.
 * Taken ~350 ms after the step on a side thread, only if Android allows a screenshot then
 * (at most one per second). If the AI asks for its own screenshot first, that one is reused.
 * Blocked apps, a focused password field and protected (black) screens are saved as "hidden".
 * Pictures stay in the app's private storage; nothing here is ever sent anywhere.
 */
object StepShots {
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var pending: Pair<TaskHistory.Task, TaskHistory.Step>? = null

    /** Called on the command thread right after an action step was recorded. */
    fun after(svc: PhoneAccessibilityService, ts: Pair<TaskHistory.Task, TaskHistory.Step>) {
        if (!Prefs.stepImages) return
        if (mustHide(svc)) { TaskHistory.imageDone(ts.second, "hidden"); return }
        pending = ts
        val seq = CommandExecutor.cmdSeq
        exec.execute {
            try {
                Thread.sleep(350)
                if (pending !== ts) return@execute
                // A newer command is running: its own screenshot (if any) fills this picture.
                if (CommandExecutor.cmdSeq != seq) return@execute
                val s = PhoneAccessibilityService.instance ?: return@execute
                if (mustHide(s)) { pending = null; TaskHistory.imageDone(ts.second, "hidden"); return@execute }
                val bmp = Actions.grabForThumb(s) ?: return@execute
                save(ts, bmp)
                bmp.recycle()
            } catch (e: Exception) { }
        }
    }

    /** The AI took a screenshot: use it for the last step if that step has no picture yet. */
    fun fromShot(svc: PhoneAccessibilityService, full: Bitmap) {
        val ts = pending ?: return
        if (!Prefs.stepImages || ts.second.img.isNotEmpty()) return
        if (mustHide(svc)) { pending = null; TaskHistory.imageDone(ts.second, "hidden"); return }
        save(ts, full)
    }

    private fun mustHide(svc: PhoneAccessibilityService): Boolean {
        if (Prefs.isBlocked(svc.currentPackage())) return true
        val f = try { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (e: Exception) { null }
        return f != null && ScreenReader.isSensitive(f)
    }

    /** A protected screen (FLAG_SECURE) comes back black. */
    private fun isBlack(b: Bitmap): Boolean {
        var bright = 0
        for (i in 1..10) for (j in 1..10) {
            val p = b.getPixel((b.width * i / 11).coerceIn(0, b.width - 1), (b.height * j / 11).coerceIn(0, b.height - 1))
            val l = ((p shr 16) and 0xff) + ((p shr 8) and 0xff) + (p and 0xff)
            if (l > 24) bright++
        }
        return bright == 0
    }

    @Synchronized
    private fun save(ts: Pair<TaskHistory.Task, TaskHistory.Step>, full: Bitmap) {
        if (pending !== ts) return
        pending = null
        if (ts.second.img.isNotEmpty()) return
        if (isBlack(full)) { TaskHistory.imageDone(ts.second, "hidden"); return }
        val w = 360
        val h = (full.height * w.toFloat() / full.width).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(full, w, h, true)
        try {
            val f: File = TaskHistory.imageFile(ts.first, ts.second)
            f.parentFile?.mkdirs()
            f.outputStream().use { small.compress(Bitmap.CompressFormat.WEBP_LOSSY, 60, it) }
            TaskHistory.imageDone(ts.second, "y")
        } catch (e: Exception) {
        } finally {
            if (small !== full) small.recycle()
        }
    }
}
