package com.rakib.tappilot

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Point 12: clipboard. Writing works from the background. Reading needs focus on Android 10+, so a
 * clear 1-pixel screen opens for a moment, reads, and closes. Sensitive clips are never returned.
 */
object Clip {
    private const val MAX = 10_000
    private val main = Handler(Looper.getMainLooper())
    internal val pending = AtomicReference<CountDownLatch?>(null)
    internal val result = AtomicReference<JSONObject?>(null)

    private fun toast(text: String) = main.post { Toast.makeText(App.instance, text, Toast.LENGTH_SHORT).show() }

    fun set(text: String, ai: String): JSONObject {
        val latch = CountDownLatch(1)
        var err: Exception? = null
        main.post {
            try {
                val cm = App.instance.getSystemService(ClipboardManager::class.java)!!
                cm.setPrimaryClip(ClipData.newPlainText(Config.APP_NAME, text.take(MAX)))
            } catch (e: Exception) { err = e }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        if (err != null) throw CmdError("failed", "Could not copy the text.")
        toast("$ai copied text")
        return JSONObject().put("ok", true).put("chars", text.take(MAX).length)
    }

    fun get(ai: String): JSONObject {
        if (!Prefs.clipRead) throw CmdError("not_enabled", "Reading the clipboard is off. Ask the user to turn on Let AI read clipboard in the app's Settings.")
        val latch = CountDownLatch(1)
        result.set(null)
        pending.set(latch)
        App.instance.startActivity(Intent(App.instance, ClipActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        val ok = latch.await(3, TimeUnit.SECONDS)
        pending.set(null)
        val out = result.getAndSet(null)
        if (!ok || out == null) throw CmdError("failed", "Could not read the clipboard just now. Try again.")
        toast("$ai read your clipboard")
        return out
    }

    /** Called by ClipActivity once it has focus. */
    internal fun readNow(): JSONObject {
        val cm = App.instance.getSystemService(ClipboardManager::class.java)!!
        val clip = cm.primaryClip ?: return JSONObject().put("text", "").put("sensitive", false).put("empty", true)
        val desc = clip.description
        val flagged = Build.VERSION.SDK_INT >= 33 &&
            desc?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        val text = (0 until clip.itemCount).joinToString("\n") {
            clip.getItemAt(it).coerceToText(App.instance)?.toString().orEmpty()
        }
        val sensitive = flagged || Secrets.looksOtp(text) || Secrets.looksCard(text)
        return if (sensitive) JSONObject().put("text", JSONObject.NULL).put("sensitive", true)
        else JSONObject().put("text", text.take(MAX)).put("sensitive", false).put("truncated", text.length > MAX)
    }
}

/** Clear, tiny screen that only exists to read the clipboard (Android allows that only with focus). */
class ClipActivity : Activity() {
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        window.setLayout(1, 1)
        window.decorView.postDelayed({ finishRead() }, 1500)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) finishRead()
    }

    private fun finishRead() {
        if (done) return
        done = true
        try {
            if (hasWindowFocus()) Clip.result.set(Clip.readNow())
        } catch (e: Exception) { }
        Clip.pending.get()?.countDown()
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
