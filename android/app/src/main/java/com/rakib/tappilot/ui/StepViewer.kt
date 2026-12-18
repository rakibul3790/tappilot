package com.rakib.tappilot.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.rakib.tappilot.DeviceInfo
import com.rakib.tappilot.TaskHistory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Point 9: replay one AI task step by step. Each step shows its picture (taken after the step)
 * with the touch point marked, what the AI did, and how long it took. Swipe or Prev/Next to move,
 * Play shows one step per second. Pictures never leave the phone.
 */
object StepViewer {
    fun show(act: Activity, t: TaskHistory.Task, pal: Palette) {
        if (t.stepList.isEmpty()) {
            android.app.AlertDialog.Builder(act).setTitle(TaskHistory.titleOf(t))
                .setMessage("This task has no saved steps. Steps are saved from version 1.5.0 on.")
                .setPositiveButton("OK", null).show()
            return
        }
        val d = Dialog(act)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dp = { v: Int -> (v * act.resources.displayMetrics.density).toInt() }
        val main = Handler(Looper.getMainLooper())
        var idx = 0
        var playing = false

        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = Ui.bg(act, pal.bg, 22)
        }
        root.addView(Ui.text(act, TaskHistory.titleOf(t), 16f, pal.t1, bold = true).apply { maxLines = 2 })
        val fmt = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        root.addView(Ui.text(act, "${t.ai} · ${fmt.format(Date(t.start))} · ${TaskHistory.duration(t.durationMs())}", 12.5f, pal.t2)
            .apply { setPadding(0, dp(2), 0, dp(10)) })

        val frame = FrameLayout(act).apply { background = Ui.bg(act, pal.surf2, 14); clipToOutline = true }
        val img = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val none = Ui.text(act, "", 13.5f, pal.t3).apply { gravity = Gravity.CENTER }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(none, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val h = (act.resources.displayMetrics.heightPixels * 0.5f).toInt()
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        val count = Ui.text(act, "", 12f, pal.t3, bold = true).apply { setPadding(0, dp(10), 0, 0) }
        val what = Ui.text(act, "", 14.5f, pal.t1, bold = true).apply { setPadding(0, dp(2), 0, 0); maxLines = 3 }
        val info = Ui.text(act, "", 12.5f, pal.t2).apply { setPadding(0, dp(2), 0, dp(10)) }
        root.addView(count); root.addView(what); root.addView(info)

        val (sw, _) = DeviceInfo.screenSize(act)
        var shown: Bitmap? = null

        fun draw() {
            val st = t.stepList[idx]
            count.text = "Step ${idx + 1} of ${t.stepList.size}"
            what.text = st.text.ifBlank { st.tool.replace('_', ' ') }
            val parts = ArrayList<String>()
            parts.add(if (st.ok) "Done" else "Did not work")
            parts.add("${st.tookMs} ms")
            if (st.fixed.isNotBlank()) parts.add("Auto fix: ${st.fixed.replace("closed_popup:", "closed popup ")}")
            info.text = parts.joinToString(" · ")
            info.setTextColor(if (st.ok) pal.t2 else pal.danger)
            img.setImageDrawable(null)
            shown?.recycle(); shown = null
            when (st.img) {
                "y" -> {
                    val b = try { BitmapFactory.decodeFile(TaskHistory.imageFile(t, st).path) } catch (e: Exception) { null }
                    if (b == null) { none.text = "Picture was removed"; none.visibility = android.view.View.VISIBLE }
                    else {
                        none.visibility = android.view.View.GONE
                        val m = b.copy(Bitmap.Config.ARGB_8888, true)
                        b.recycle()
                        if (st.x >= 0 && st.y >= 0 && sw > 0) {
                            val k = m.width.toFloat() / sw
                            val c = Canvas(m)
                            val p = Paint(Paint.ANTI_ALIAS_FLAG)
                            p.style = Paint.Style.FILL; p.color = 0x55FF3B30
                            c.drawCircle(st.x * k, st.y * k, m.width * 0.06f, p)
                            p.style = Paint.Style.STROKE; p.strokeWidth = m.width * 0.012f; p.color = 0xFFFF3B30.toInt()
                            c.drawCircle(st.x * k, st.y * k, m.width * 0.06f, p)
                        }
                        shown = m
                        img.setImageBitmap(m)
                    }
                }
                "hidden" -> { none.text = "Hidden (private screen)"; none.visibility = android.view.View.VISIBLE }
                else -> { none.text = "No picture for this step"; none.visibility = android.view.View.VISIBLE }
            }
        }

        val row = Ui.row(act)
        lateinit var playBtn: android.widget.Button
        val prev = Ui.button(act, "Prev", "ghost") { playing = false; playBtn.text = "Play"; if (idx > 0) { idx--; draw() } }
        val next = Ui.button(act, "Next", "ghost") { playing = false; playBtn.text = "Play"; if (idx < t.stepList.size - 1) { idx++; draw() } }
        val tick = object : Runnable {
            override fun run() {
                if (!playing) return
                if (idx < t.stepList.size - 1) { idx++; draw(); main.postDelayed(this, 1000) }
                else { playing = false; playBtn.text = "Play" }
            }
        }
        playBtn = Ui.button(act, "Play", "primary") {
            playing = !playing
            playBtn.text = if (playing) "Pause" else "Play"
            if (playing) {
                if (idx >= t.stepList.size - 1) { idx = 0; draw() }
                main.postDelayed(tick, 1000)
            } else main.removeCallbacks(tick)
        }
        row.addView(prev, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        row.addView(playBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
        row.addView(next, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        root.addView(row)
        root.addView(Ui.button(act, "Close", "ghost") { d.dismiss() }, Ui.lp(act, 8))

        // Swipe left / right on the picture, like photos.
        val gd = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) < abs(vy)) return false
                playing = false; playBtn.text = "Play"
                if (vx < 0 && idx < t.stepList.size - 1) { idx++; draw() }
                else if (vx > 0 && idx > 0) { idx--; draw() }
                return true
            }
        })
        frame.setOnTouchListener { _, ev -> gd.onTouchEvent(ev) }

        d.setContentView(root)
        d.window?.setBackgroundDrawable(ColorDrawable(0))
        d.window?.setLayout((act.resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        d.setOnDismissListener { playing = false; main.removeCallbacks(tick); img.setImageDrawable(null); shown?.recycle(); shown = null }
        draw()
        d.show()
    }
}
