package com.rakib.tappilot.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.rakib.tappilot.ActivityLog
import com.rakib.tappilot.A11yHealth
import com.rakib.tappilot.Config
import com.rakib.tappilot.CursorOverlay
import com.rakib.tappilot.EdgeGlow
import com.rakib.tappilot.IslandOverlay
import com.rakib.tappilot.Mode
import com.rakib.tappilot.ModeManager
import com.rakib.tappilot.PhoneAccessibilityService
import com.rakib.tappilot.Prefs
import com.rakib.tappilot.RelayService
import com.rakib.tappilot.SecureStore
import com.rakib.tappilot.TaskHistory
import com.rakib.tappilot.Theme
import com.rakib.tappilot.ActivityPill
import com.rakib.tappilot.DeviceInfo
import com.rakib.tappilot.CmdError
import com.rakib.tappilot.CommandExecutor
import com.rakib.tappilot.Macros
import com.rakib.tappilot.Media
import com.rakib.tappilot.NotifListener
import com.rakib.tappilot.Schedules
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    companion object {
        private const val REQ_CURSOR = 41
        /** Cursor colors in Settings. 0 = Auto (each AI's own color). */
        val CURSOR_COLORS = listOf(0, 0xFFD97757.toInt(), 0xFF2B44D6.toInt(), 0xFF30A46C.toInt(), 0xFF8E4EC6.toInt(),
            0xFFE5484D.toInt(), 0xFFF5A524.toInt(), 0xFF16161A.toInt(), 0xFFFFFFFF.toInt())
    }

    private lateinit var root: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var nav: LinearLayout
    private var tab = "home"
    private val handler = Handler(Looper.getMainLooper())
    private var aiCode: String? = null
    private var aiCodeUntil = 0L
    private var aiList: JSONArray? = null
    private var aiListError: String? = null
    private var apps: List<Pair<String, String>>? = null
    private lateinit var pal: Palette

    private val refresher: () -> Unit = { if (tab == "home" || tab == "activity") render() }
    private val macroRefresher: () -> Unit = { handler.post { if (tab == "macros") render() } }
    private val taskRefresher: () -> Unit = { handler.post { if (tab == "home") render() } }
    private val ticker = object : Runnable {
        override fun run() {
            if (tab == "home" || (tab == "connect" && aiCode != null)) render()
            handler.postDelayed(this, if (tab == "connect") 1000L else 15_000L)
        }
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        pal = Ui.resolve(this)
        setTheme(if (pal.dark) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        tab = savedInstanceState?.getString("tab") ?: intent?.getStringExtra("tab") ?: "home"
        window.statusBarColor = pal.bg
        window.navigationBarColor = pal.surf
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsets.CONSUMED
        }
        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        content = Ui.column(this, 20, 10)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(pal.line) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
        nav = Ui.row(this).apply {
            setBackgroundColor(pal.surf)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        root.addView(nav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        // Only after setContentView: before that the window has no decor view and this crashes on Android 15.
        val light = if (pal.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(light,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", tab)
    }

    override fun onResume() {
        super.onResume()
        if (Ui.resolve(this).dark != pal.dark) { recreate(); return }
        ModeManager.addListener(refresher)
        RelayService.addListener(refresher)
        ActivityLog.addListener(refresher)
        TaskHistory.addListener(taskRefresher)
        Macros.addListener(macroRefresher)
        Schedules.addListener(macroRefresher)
        if (SecureStore.hasToken()) RelayService.start(this)
        handler.post(ticker)
        if (tab == "connect" && aiList == null) loadAis()
        render()
    }

    override fun onPause() {
        ModeManager.removeListener(refresher)
        RelayService.removeListener(refresher)
        ActivityLog.removeListener(refresher)
        TaskHistory.removeListener(taskRefresher)
        Macros.removeListener(macroRefresher)
        Schedules.removeListener(macroRefresher)
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tab == "apps") { go("settings"); return }
        if (tab == "macros") { go("activity"); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------- layout ----------------
    private fun render() {
        content.removeAllViews()
        if (!SecureStore.hasToken()) {
            nav.visibility = View.GONE
            pairScreen()
            return
        }
        nav.visibility = View.VISIBLE
        buildNav()
        when (tab) {
            "connect" -> connectScreen()
            "activity" -> activityScreen()
            "settings" -> settingsScreen()
            "apps" -> appsScreen()
            "macros" -> macrosScreen()
            else -> homeScreen()
        }
    }

    private fun go(t: String) {
        tab = t
        if (t == "connect") loadAis()
        scroll.scrollTo(0, 0)
        render()
    }

    private fun buildNav() {
        nav.removeAllViews()
        val items = listOf(
            Triple("home", "Home", "ic_nav_home"),
            Triple("connect", "Connect", "ic_nav_connect"),
            Triple("activity", "Activity", "ic_nav_activity"),
            Triple("settings", "Settings", "ic_nav_settings"),
        )
        for ((key, label, icon) in items) {
            val sel = key == tab || (key == "settings" && tab == "apps")
            val col = Ui.column(this).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(2))
                setOnClickListener { go(key) }
            }
            val pill = FrameLayout(this).apply {
                if (sel) background = Ui.bg(this@MainActivity, pal.accBg, 14)
            }
            val ic = Ui.icon(this, icon, if (sel) pal.acc else pal.t2, 22)
            if (ic != null) pill.addView(ic, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            col.addView(pill, LinearLayout.LayoutParams(dp(56), dp(30)))
            col.addView(Ui.text(this, label, 11.5f, if (sel) pal.t1 else pal.t2, bold = sel).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, 0)
            })
            nav.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun header() {
        val r = Ui.row(this).apply { setPadding(dp(2), dp(8), dp(2), dp(4)) }
        r.addView(Ui.logo(this, 34), LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) })
        r.addView(Ui.text(this, Config.APP_NAME, 20f, pal.t1, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val online = RelayService.connected
        val chip = Ui.row(this).apply {
            background = Ui.bg(this@MainActivity, if (online) pal.okBg else pal.amberBg, 14)
            setPadding(dp(10), dp(5), dp(12), dp(5))
        }
        chip.addView(View(this).apply { background = Ui.bg(this@MainActivity, if (online) pal.ok else pal.amber, 4) },
            LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
        chip.addView(Ui.text(this, if (online) "Connected" else "Offline", 12.5f, if (online) pal.ok else pal.amber, bold = true))
        r.addView(chip)
        content.addView(r)
    }

    private fun title(s: String, sub: String? = null) {
        content.addView(Ui.text(this, s, 26f, pal.t1, bold = true).apply { setPadding(dp(2), dp(14), 0, 0) })
        if (sub != null) content.addView(Ui.text(this, sub, 13.5f, pal.t2).apply { setPadding(dp(2), dp(4), 0, dp(4)) })
    }

    private fun add(v: View, top: Int = 12) = content.addView(v, Ui.lp(this, top))

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun host(url: String) = url.removePrefix("https://").removePrefix("http://")

    private fun modeColor(m: Mode) = when (m) { Mode.OFF -> pal.ink; Mode.VIEW -> pal.amber; Mode.CONTROL -> pal.acc }

    /** A row inside a card: title, small text, something on the right. */
    private fun settingRow(name: String, sub: String?, trailing: View?, onClick: (() -> Unit)? = null): View {
        val r = Ui.row(this).apply {
            setPadding(0, dp(10), 0, dp(10))
            onClick?.let { c -> setOnClickListener { c() } }
        }
        val col = Ui.column(this)
        col.addView(Ui.text(this, name, 15f, pal.t1, bold = true))
        if (sub != null) col.addView(Ui.text(this, sub, 12.5f, pal.t2).apply { setPadding(0, dp(2), 0, 0) })
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        if (trailing != null) r.addView(trailing)
        return r
    }

    private fun chevron(): View = Ui.text(this, "›", 22f, pal.t3)

    // ---------------- Home ----------------
    private fun homeScreen() {
        header()
        val mode = ModeManager.mode
        val mc = Ui.card(this).apply { setPadding(dp(18), dp(18), dp(18), dp(16)) }
        val top = Ui.row(this)
        top.addView(Ui.caps(this, "Mode"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (ModeManager.offAt > 0) {
            val left = ((ModeManager.offAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1
            top.addView(Ui.text(this, "Turns off in $left min", 12.5f, pal.t2))
        }
        mc.addView(top)
        val word = when (mode) { Mode.OFF -> "Off"; Mode.VIEW -> "View only"; Mode.CONTROL -> "Control" }
        mc.addView(Ui.text(this, word, 34f, if (mode == Mode.OFF) pal.t1 else modeColor(mode), bold = true).apply {
            setPadding(0, dp(6), 0, 0)
        })
        val explain = when (mode) {
            Mode.OFF -> "AI can't see or do anything."
            Mode.VIEW -> "AI can see the screen but can't tap or type."
            Mode.CONTROL -> "AI can tap and type. Important actions ask you first."
        }
        mc.addView(Ui.text(this, explain, 13.5f, pal.t2).apply { setPadding(0, dp(2), 0, 0) })
        val seg = Ui.segmented(this, listOf("off" to "Off", "view" to "View only", "control" to "Control"), mode.wire,
            { k -> modeColor(Mode.values().first { it.wire == k }) }) { k -> chooseMode(Mode.values().first { it.wire == k }) }
        mc.addView(seg, Ui.lp(this, 16))
        if (mode != Mode.OFF) mc.addView(Ui.button(this, "Stop now", "danger") { ModeManager.set(Mode.OFF) }, Ui.lp(this, 10))
        add(mc, 10)

        // Today: three equal cards (the running task counts too).
        val today = TaskHistory.today()
        val now = System.currentTimeMillis()
        val nTasks = today.size
        val nSteps = today.sumOf { it.steps }
        val aiMs = today.sumOf { it.durationMs(now) }
        val trio = Ui.row(this)
        trio.addView(statCard("Tasks", "$nTasks", "today"), LinearLayout.LayoutParams(0, dp(100), 1f).apply { marginEnd = dp(5) })
        trio.addView(statCard("Steps", "$nSteps", "today"), LinearLayout.LayoutParams(0, dp(100), 1f).apply { marginStart = dp(5); marginEnd = dp(5) })
        trio.addView(statCard("AI time", if (aiMs < 60_000) "${aiMs / 1000}s" else "${aiMs / 60_000}m", "today"),
            LinearLayout.LayoutParams(0, dp(100), 1f).apply { marginStart = dp(5) })
        add(trio, 12)
        if (!RelayService.connected) RelayService.lastError?.let { add(Ui.text(this, it, 12.5f, pal.amber).apply { setPadding(dp(2), 0, 0, 0) }, 8) }

        permissionCard()?.let { add(it, 12) }

        // Which AI did how much today.
        if (today.isNotEmpty()) {
            add(Ui.label(this, "By AI today"), 4)
            val c = Ui.card(this)
            today.groupBy { it.ai }.entries.sortedByDescending { it.value.size }.forEachIndexed { i, (ai, list) ->
                if (i > 0) c.addView(Ui.divider(this))
                val r = Ui.row(this).apply { setPadding(0, dp(8), 0, dp(8)) }
                r.addView(Ui.text(this, ai, 14f, pal.t1, bold = true).apply { maxLines = 1 },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val n = list.size
                r.addView(Ui.text(this, "$n ${if (n == 1) "task" else "tasks"} · ${TaskHistory.duration(list.sumOf { it.durationMs(now) })}", 12.5f, pal.t2))
                c.addView(r)
            }
            add(c, 6)
        }

        // Last 7 days.
        add(Ui.label(this, "Last 7 days"), 4)
        val chart = Ui.card(this).apply { setPadding(dp(14), dp(14), dp(14), dp(10)) }
        chart.addView(WeekChart(this, TaskHistory.last7(), pal, Theme.current.islandAccent),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        add(chart, 6)

        // Recent AI tasks.
        val recent = TaskHistory.recent(5)
        add(Ui.label(this, "Recent tasks"), 4)
        if (recent.isEmpty()) add(Ui.text(this, "No AI tasks yet. They show here once an AI works in Control.", 13.5f, pal.t3).apply { setPadding(dp(4), 0, 0, 0) }, 4)
        else {
            val c = Ui.card(this)
            recent.forEachIndexed { i, t -> if (i > 0) c.addView(Ui.divider(this)); c.addView(taskRow(t, now)) }
            add(c, 6)
        }
        content.addView(Ui.spacer(this, 16))
    }

    private fun taskRow(t: TaskHistory.Task, now: Long): View {
        val r = Ui.row(this).apply { setPadding(0, dp(8), 0, dp(8)); isClickable = true }
        val col = Ui.column(this)
        col.addView(Ui.text(this, TaskHistory.titleOf(t), 14f, pal.t1, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        val whenText = if (t.running) "working now" else TaskHistory.ago(t.end, now)
        col.addView(Ui.text(this, "${t.ai} · $whenText", 12.5f, pal.t2).apply { maxLines = 1 })
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val (word, color) = when {
            t.running -> "Running" to pal.acc
            t.how == "finished" -> "Done" to pal.ok
            t.how.startsWith("mode") -> "Stopped" to pal.danger
            else -> "Ended" to pal.t3
        }
        r.addView(Ui.text(this, word, 12f, color, bold = true).apply { gravity = Gravity.END; setPadding(dp(8), 0, 0, 0) })
        r.setOnClickListener { StepViewer.show(this, t, pal) }
        r.setOnLongClickListener { saveTaskAsMacro(t); true }
        return r
    }

    private fun taskDetails(t: TaskHistory.Task) {
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        val how = when {
            t.running -> "Still running"
            t.how == "finished" -> "Finished by the AI"
            t.how.startsWith("mode") -> "Stopped (mode changed to ${t.how.removePrefix("mode ").replaceFirstChar { it.uppercase() }})"
            t.how == "lost" -> "The app was closed during the task"
            t.how == "quiet" -> "Ended after no AI steps for a while"
            else -> "Ended"
        }
        val msg = "AI: ${t.ai}\nStarted: ${fmt.format(Date(t.start))}\nTime: ${TaskHistory.duration(t.durationMs(now))}\n" +
            "Steps: ${t.steps}\n$how"
        AlertDialog.Builder(this).setTitle(TaskHistory.titleOf(t)).setMessage(msg).setPositiveButton("OK", null).show()
    }

    /** Seven bars, oldest on the left, today on the right (in the theme colour). */
    @SuppressLint("ViewConstructor")
    private class WeekChart(ctx: Context, val counts: IntArray, val pal: Palette, val accent: Int) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val days: List<String> = (6 downTo 0).map { back ->
            if (back == 0) "Today" else SimpleDateFormat("EEE", Locale.getDefault()).format(Date(TaskHistory.dayStart(back)))
        }
        override fun onDraw(c: Canvas) {
            val max = (counts.maxOrNull() ?: 0).coerceAtLeast(1)
            val labelH = 16 * d
            val numH = 14 * d
            val slot = width / 7f
            val barW = (slot * 0.46f).coerceAtMost(22 * d)
            val top = numH
            val bottom = height - labelH - 4 * d
            paint.textAlign = Paint.Align.CENTER
            for (i in 0 until 7) {
                val cx = slot * i + slot / 2
                val h = (bottom - top) * counts[i] / max
                val r = RectF(cx - barW / 2, bottom - h.coerceAtLeast(3 * d), cx + barW / 2, bottom)
                paint.color = if (counts[i] == 0) pal.line else if (i == 6) accent else Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent))
                c.drawRoundRect(r, 5 * d, 5 * d, paint)
                paint.textSize = 10.5f * d
                if (counts[i] > 0) { paint.color = pal.t2; c.drawText("${counts[i]}", cx, r.top - 3 * d, paint) }
                paint.color = if (i == 6) pal.t1 else pal.t3
                paint.isFakeBoldText = i == 6
                c.drawText(days[i], cx, height - 3 * d, paint)
                paint.isFakeBoldText = false
            }
        }
    }

    private fun statCard(cap: String, big: String, small: String): View {
        val c = Ui.card(this).apply { setPadding(dp(16), dp(14), dp(16), dp(14)) }
        c.addView(Ui.caps(this, cap))
        c.addView(Ui.text(this, big, 22f, pal.t1, bold = true).apply { setPadding(0, dp(6), 0, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        c.addView(Ui.text(this, small, 12.5f, pal.t2).apply { maxLines = 1 })
        return c
    }

    private fun chooseMode(m: Mode) {
        if (m == Mode.OFF) { ModeManager.set(m); return }
        if (!A11yHealth.enabledInSettings(this)) {
            toast("Turn on the Accessibility service first")
            openAccessibility()
            return
        }
        // On in Settings: check it really works, repair if needed (off the main thread).
        Thread {
            val p = A11yHealth.ensure(applicationContext)
            runOnUiThread {
                if (p.usable) {
                    ModeManager.set(m)
                } else {
                    toast(when (p.state) {
                        A11yHealth.State.NO_WINDOW -> "Can't read the screen yet. Try again, or tap Fix."
                        else -> "Accessibility is on but not running. Tap Fix."
                    })
                }
                render()
            }
        }.start()
    }

    /** Fix button: try the automatic repair first, then send the user to Settings if it fails. */
    private fun fixAccessibility() {
        Thread {
            val p = A11yHealth.ensure(applicationContext, 4000)
            runOnUiThread {
                if (p.usable) toast("Accessibility works again")
                else { toast("Turn ${Config.APP_NAME} Off, then On here"); openAccessibility() }
                render()
            }
        }.start()
    }

    private fun accessibilityOn() = PhoneAccessibilityService.instance != null
    private fun autoOffLabel(m: Int) = when { m == 0 -> "Never"; m < 60 -> "${m}m"; else -> "${m / 60}h" }
    private fun accessibilityStuck() = !accessibilityOn() && A11yHealth.enabledInSettings(this)
    private fun notificationsOn() = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun batteryOk() = getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)

    private fun permissionCard(): View? {
        if (accessibilityOn() && notificationsOn() && batteryOk()) return null
        val c = Ui.card(this).apply { background = Ui.bg(this@MainActivity, pal.amberBg, 16) }
        c.addView(Ui.text(this, "Finish setup", 16f, pal.t1, bold = true))
        if (accessibilityStuck()) {
            c.addView(permRow("Accessibility not running", "It is On in Settings, but Android stopped it.", "Fix") { fixAccessibility() })
        } else if (!accessibilityOn()) {
            c.addView(permRow("Accessibility service", "Needed to see the screen and tap.", "Turn on") { openAccessibility() })
            c.addView(Ui.text(this, "Greyed out? App info → ⋮ (top right) → Allow restricted settings, then try again.", 12.5f, pal.t2))
            c.addView(Ui.button(this, "Open App info", "link") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            })
        }
        if (!notificationsOn()) c.addView(permRow("Notifications", "Shows the Stop button and approvals.", "Allow") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        })
        if (!batteryOk()) c.addView(permRow("Battery: unrestricted", "Keeps the link alive in the background.", "Allow") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        })
        return c
    }

    private fun permRow(name: String, desc: String, action: String, onClick: () -> Unit): View {
        val r = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
        val col = Ui.column(this)
        col.addView(Ui.text(this, name, 14.5f, pal.t1, bold = true))
        col.addView(Ui.text(this, desc, 12.5f, pal.t2))
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(Ui.button(this, action, "primary", onClick), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
        return r
    }

    private fun openAccessibility() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private fun logRow(e: ActivityLog.Entry): View {
        val r = Ui.row(this).apply { setPadding(0, dp(6), 0, dp(6)) }
        r.addView(Ui.text(this, timeFmt.format(Date(e.time)), 12.5f, pal.t3), LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT))
        val col = Ui.column(this)
        col.addView(Ui.text(this, e.tool.replace('_', ' '), 13.5f, pal.t1, bold = true))
        col.addView(Ui.text(this, e.detail, 12.5f, pal.t2).apply { maxLines = 2 })
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val (word, color) = when (e.result) {
            ActivityLog.Result.OK -> (e.ai ?: "done") to pal.ok
            ActivityLog.Result.DENIED -> "denied" to pal.danger
            ActivityLog.Result.BLOCKED -> "blocked" to pal.danger
            ActivityLog.Result.FAILED -> "failed" to pal.amber
            ActivityLog.Result.INFO -> "" to pal.t3
        }
        r.addView(Ui.text(this, word, 12f, color, bold = true).apply { gravity = Gravity.END; setPadding(dp(8), 0, 0, 0) })
        return r
    }

    // ---------------- Connect ----------------
    private fun stepHead(n: Int, text: String): View {
        val r = Ui.row(this).apply { setPadding(dp(2), dp(20), 0, dp(2)) }
        r.addView(Ui.text(this, "$n", 12f, pal.onInk, bold = true).apply {
            gravity = Gravity.CENTER
            background = Ui.bg(this@MainActivity, pal.ink, 11)
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) })
        r.addView(Ui.text(this, text, 15f, pal.t1, bold = true))
        return r
    }

    private fun connectScreen() {
        val mcp = Prefs.mcpUrl.ifEmpty { Prefs.relayUrl + "/mcp" }
        header()
        title("Connect an AI", "Each AI gets its own access. Remove it any time.")

        content.addView(stepHead(1, "Add this address in your AI app"))
        val s1 = Ui.card(this)
        val addr = Ui.row(this)
        addr.addView(Ui.text(this, mcp, 13.5f, pal.t1, mono = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        addr.addView(Ui.iconButton(this, "ic_copy", "Copy") { copy("MCP address", mcp, false) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        s1.addView(addr)
        qr(mcp)?.let { bmp ->
            val box = FrameLayout(this).apply {
                background = Ui.bg(this@MainActivity, Color.WHITE, 14)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                addView(ImageView(this@MainActivity).apply { setImageBitmap(bmp) })
            }
            s1.addView(box, LinearLayout.LayoutParams(dp(176), dp(176)).apply { topMargin = dp(14); gravity = Gravity.CENTER_HORIZONTAL })
        }
        s1.addView(Ui.text(this, "Claude: Settings → Connectors → Add custom connector", 12.5f, pal.t2).apply { setPadding(0, dp(12), 0, 0) })
        add(s1, 8)

        content.addView(stepHead(2, "When it asks to sign in, enter this code"))
        val s2 = Ui.card(this)
        val code = aiCode
        val left = (aiCodeUntil - System.currentTimeMillis()) / 1000
        if (code != null && left > 0) {
            val cr = Ui.row(this)
            cr.addView(Ui.text(this, code.take(3) + " " + code.drop(3), 30f, pal.t1, mono = true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            cr.addView(Ui.iconButton(this, "ic_copy", "Copy") { copy("Sign-in code", code, true) }, LinearLayout.LayoutParams(dp(40), dp(40)))
            s2.addView(cr)
            s2.addView(Ui.text(this, "One-time use · expires in %d:%02d".format(left / 60, left % 60), 12.5f, pal.amber).apply { setPadding(0, dp(4), 0, 0) })
        } else {
            aiCode = null
            s2.addView(Ui.button(this, "Get sign-in code", "primary") { newAiCode() })
        }
        add(s2, 8)

        content.addView(stepHead(3, "Allow it on this phone"))
        add(Ui.text(this, "A popup shows the AI's name. Tap Allow only if you just added it.", 13f, pal.t2).apply {
            setPadding(dp(34), 0, 0, 0)
        }, 2)

        val listHead = Ui.row(this)
        listHead.addView(Ui.label(this, "AI access"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        listHead.addView(Ui.button(this, "Refresh", "link") { loadAis() })
        add(listHead, 4)
        val list = Ui.card(this)
        val ais = aiList
        when {
            aiListError != null -> list.addView(Ui.text(this, aiListError!!, 13.5f, pal.amber))
            ais == null -> list.addView(Ui.text(this, "Loading…", 13.5f, pal.t3))
            ais.length() == 0 -> list.addView(Ui.text(this, "No AI connected yet.", 13.5f, pal.t3))
            else -> for (i in 0 until ais.length()) {
                if (i > 0) list.addView(Ui.divider(this))
                list.addView(aiRow(ais.getJSONObject(i)))
            }
        }
        add(list, 6)
        add(Ui.text(this, "View / Control on each AI: what that AI may do when the phone is in Control.", 12f, pal.t3).apply {
            setPadding(dp(4), 0, 0, 0)
        }, 6)
        add(Ui.button(this, "App can't sign in? Create an access key instead", "link") { createKeyDialog() }, 6)
        content.addView(Ui.spacer(this, 16))
    }

    private fun avatarColor(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("claude") -> 0xFFD97757.toInt()
            n.contains("gpt") || n.contains("openai") -> 0xFF10A37F.toInt()
            n.contains("gemini") -> 0xFF4C8DF6.toInt()
            else -> 0xFF5D6B8A.toInt()
        }
    }

    private fun aiRow(ai: JSONObject): View {
        val id = ai.optString("id")
        val name = ai.optString("name")
        val col0 = Ui.column(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        val r = Ui.row(this)
        r.addView(Ui.text(this, name.take(1).uppercase(), 15f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = Ui.bg(this@MainActivity, avatarColor(name), 18)
        }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
        val col = Ui.column(this)
        col.addView(Ui.text(this, name, 15f, pal.t1, bold = true).apply { setOnClickListener { renameDialog(ai) } })
        val last = ai.optDouble("last_used", 0.0)
        val kind = if (ai.optString("kind") == "key") "access key" else "signed in"
        val used = if (last > 0) "used " + SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date((last * 1000).toLong())) else "not used yet"
        col.addView(Ui.text(this, "$kind · $used", 12.5f, pal.t2))
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(Ui.iconButton(this, "ic_remove", "✕") {
            AlertDialog.Builder(this)
                .setTitle("Remove $name?")
                .setMessage("It loses access right away.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    RelayService.rpc("revoke_ai", JSONObject().put("id", id)) { _, err ->
                        if (err != null) toast(err) else loadAis()
                    }
                }.show()
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        col0.addView(r)
        val mode = Prefs.aiMode(id)
        val seg = Ui.segmented(this, listOf("view" to "View only", "control" to "Control"), mode,
            { k -> if (k == "view") pal.amber else pal.acc }) { k ->
            Prefs.setAiMode(id, k)
            render()
        }
        col0.addView(seg, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10); marginStart = dp(48)
        })
        return col0
    }

    private fun loadAis() {
        RelayService.rpc("list_ais") { data, err ->
            aiListError = err
            aiList = data?.optJSONArray("ais") ?: if (err == null) JSONArray() else null
            if (tab == "connect") render()
        }
    }

    private fun newAiCode() {
        RelayService.rpc("new_ai_code") { data, err ->
            if (data == null) { toast(err ?: "Failed"); return@rpc }
            aiCode = data.optString("code")
            aiCodeUntil = System.currentTimeMillis() + data.optLong("expires_in", 300) * 1000
            data.optString("mcp_url").takeIf { it.isNotEmpty() }?.let { Prefs.mcpUrl = it }
            render()
        }
    }

    private fun renameDialog(ai: JSONObject) {
        val input = Ui.input(this, "Name").apply { setText(ai.optString("name")) }
        AlertDialog.Builder(this).setTitle("Rename").setView(padded(input))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim().take(60)
                if (n.isNotEmpty()) RelayService.rpc("rename_ai", JSONObject().put("id", ai.optString("id")).put("name", n)) { _, err ->
                    if (err != null) toast(err) else loadAis()
                }
            }.show()
    }

    private fun createKeyDialog() {
        val input = Ui.input(this, "Name, for example ChatGPT")
        AlertDialog.Builder(this).setTitle("Create access key")
            .setMessage("For AI apps that can't sign in. The key is shown once; keep it private.")
            .setView(padded(input))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "AI" }.take(60)
                RelayService.rpc("create_key", JSONObject().put("name", name)) { data, err ->
                    if (data == null) { toast(err ?: "Failed"); return@rpc }
                    showKey(name, data.optString("key"), data.optString("mcp_url"))
                    loadAis()
                }
            }.show()
    }

    private fun showKey(name: String, key: String, mcp: String) {
        val box = Ui.column(this, 20, 8)
        box.addView(Ui.text(this, "Address", 12f, pal.t2))
        box.addView(Ui.text(this, mcp, 13f, pal.t1, mono = true).apply { setTextIsSelectable(true) })
        box.addView(Ui.text(this, "Header", 12f, pal.t2).apply { setPadding(0, dp(10), 0, 0) })
        box.addView(Ui.text(this, "Authorization: Bearer $key", 13f, pal.t1, mono = true).apply { setTextIsSelectable(true) })
        box.addView(Ui.text(this, "Shown only now. If it leaks, remove $name and make a new key.", 12f, pal.amber).apply {
            setPadding(0, dp(10), 0, 0)
        })
        AlertDialog.Builder(this).setTitle("Key for $name").setView(box)
            .setNeutralButton("Copy key") { _, _ -> copy("Access key", key, true) }
            .setPositiveButton("Done", null)
            .setCancelable(false)
            .show()
    }


    private fun padded(v: View): View = FrameLayout(this).apply {
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(v)
    }

    private fun copy(label: String, value: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText(label, value)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
        toast("Copied")
    }

    private fun qr(text: String): Bitmap? = try {
        val size = 400
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 0))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m.get(x, y)) 0xFF16161A.toInt() else Color.WHITE
        Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) {
        null
    }

    // ---------------- Activity ----------------
    private fun activityScreen() {
        header()
        title("Activity", "What AIs did on this phone. Tap a task to replay it, long press to save it as a macro. Kept on this phone only.")
        val mc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        mc.addView(settingRow("Macros and schedules", "${Macros.all().size} macros · ${Schedules.all().size} schedules", chevron()) { go("macros") })
        add(mc, 4)
        val tasks = TaskHistory.recent(60)
        val now = System.currentTimeMillis()
        add(Ui.label(this, "Tasks"), 4)
        if (tasks.isEmpty()) {
            add(Ui.text(this, "No AI tasks yet.", 13.5f, pal.t3).apply { setPadding(dp(4), 0, 0, 0) }, 4)
        } else {
            val c = Ui.card(this)
            tasks.forEachIndexed { i, t -> if (i > 0) c.addView(Ui.divider(this)); c.addView(historyRow(t, now)) }
            add(c, 6)
        }
        val all = ActivityLog.all()
        add(Ui.label(this, "Detailed log"), 16)
        if (!showLog) {
            add(Ui.button(this, if (all.isEmpty()) "Log is empty" else "Show detailed log (${all.size})", "ghost") { showLog = true; render() }, 6)
        } else if (all.isNotEmpty()) {
            val c = Ui.card(this)
            all.forEachIndexed { i, e -> if (i > 0) c.addView(Ui.divider(this)); c.addView(logRow(e)) }
            add(c, 6)
            add(Ui.button(this, "Hide detailed log", "ghost") { showLog = false; render() }, 6)
        }
        content.addView(Ui.spacer(this, 16))
    }

    private var showLog = false

    /** One task in the Activity list: title, AI, when, steps, result, and a small first picture. */
    private fun historyRow(t: TaskHistory.Task, now: Long): View {
        val r = Ui.row(this).apply { setPadding(0, dp(8), 0, dp(8)); isClickable = true; gravity = Gravity.CENTER_VERTICAL }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.bg(this@MainActivity, pal.surf2, 8)
            clipToOutline = true
        }
        t.stepList.lastOrNull { it.img == "y" }?.let { st ->
            try { android.graphics.BitmapFactory.decodeFile(TaskHistory.imageFile(t, st).path)?.let { thumb.setImageBitmap(it) } } catch (e: Exception) { }
        }
        r.addView(thumb, LinearLayout.LayoutParams(dp(40), dp(56)).apply { marginEnd = dp(12) })
        val col = Ui.column(this)
        col.addView(Ui.text(this, TaskHistory.titleOf(t), 14f, pal.t1, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        val whenText = if (t.running) "working now" else TaskHistory.ago(t.end, now)
        val n = t.stepList.size.coerceAtLeast(t.steps)
        col.addView(Ui.text(this, "${t.ai} · $whenText · $n ${if (n == 1) "step" else "steps"}", 12.5f, pal.t2).apply { maxLines = 1 })
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val (word, color) = when {
            t.running -> "Running" to pal.acc
            t.how == "finished" -> "Done" to pal.ok
            t.how.startsWith("mode") -> "Stopped" to pal.danger
            else -> "Ended" to pal.t3
        }
        r.addView(Ui.text(this, word, 12f, color, bold = true).apply { gravity = Gravity.END; setPadding(dp(8), 0, 0, 0) })
        r.setOnClickListener { StepViewer.show(this, t, pal) }
        return r
    }

    // ---------------- Settings ----------------
    private fun settingsScreen() {
        header()
        title("Settings")

        add(Ui.label(this, "App theme"), 4)
        add(Ui.segmented(this, listOf("system" to "System", "light" to "Light", "dark" to "Dark"), Prefs.theme) { k ->
            Prefs.theme = k
            recreate()
        }, 6)

        add(Ui.label(this, "AI theme"), 4)
        add(Ui.text(this, "One look for the round button, cursor, screen glow, island and activity text.", 13f, pal.t2).apply { setPadding(dp(2), 0, dp(2), 0) }, 2)
        val packs = Theme.PACKS
        for (rowStart in packs.indices step 2) {
            val r = Ui.row(this)
            for (k in 0..1) {
                val lp = LinearLayout.LayoutParams(0, dp(150), 1f).apply { if (k == 0) marginEnd = dp(6) else marginStart = dp(6) }
                val pk = packs.getOrNull(rowStart + k)
                if (pk == null) { r.addView(View(this), lp); continue }
                r.addView(themeCard(pk), lp)
            }
            add(r, 6)
        }
        if (Prefs.cursorColor != 0 || Prefs.glowColor != 0) {
            add(Ui.text(this, "Your own cursor or glow colour is on, so it shows instead of the theme's.", 12.5f, pal.t3).apply { setPadding(dp(2), 0, dp(2), 0) }, 4)
            add(Ui.button(this, "Reset colors to theme", "ghost") { Theme.resetColors(); render() }, 6)
        }
        content.addView(Ui.spacer(this, 6))

        add(Ui.label(this, "Dynamic Island"), 4)
        val styles = listOf(
            Triple(1, "Classic", "Opens when the AI works"),
            Triple(2, "Nudge", "Small bounce when a task starts"),
            Triple(3, "Live", "Light runs around the edge"),
            Triple(4, "Halo", "Ring around the camera"),
            Triple(5, "Glow", "Soft glow that breathes"),
            Triple(6, "Wave", "Sound wave while it works"),
            Triple(7, "Shimmer", "Light sweeps across"),
        )
        for (rowStart in styles.indices step 2) {
            val r = Ui.row(this)
            for (k in 0..1) {
                val lp = LinearLayout.LayoutParams(0, dp(146), 1f).apply {
                    if (k == 0) marginEnd = dp(6) else marginStart = dp(6)
                }
                val item = styles.getOrNull(rowStart + k)
                if (item == null) { r.addView(View(this), lp); continue }  // keeps the last card the same size
                val (id, name, desc) = item
                r.addView(styleCard(id, name, desc), lp)
            }
            add(r, if (rowStart + 2 < styles.size) 6 else 12)
        }

        add(Ui.label(this, "AI permission"), 4)
        add(Ui.segmented(this, listOf("if_needed" to "If needed", "manual" to "Manual", "bypass" to "Bypass"), Prefs.permissionMode,
            selColor = { k -> if (k == "bypass") pal.danger else pal.ink }) { k ->
            if (k == "bypass" && Prefs.permissionMode != "bypass") confirmBypass()
            else { Prefs.permissionMode = k; render() }
        }, 6)
        val permDesc = when (Prefs.permissionMode) {
            "manual" -> "The AI asks you on the phone before almost every step: taps, typing, swipes, opening apps. Only looking at the screen is free."
            "bypass" -> "The AI never asks. It works on its own, even for sending, deleting or changing settings. Passwords, PINs, OTPs and blocked apps stay blocked."
            else -> "The AI asks only for important steps, like sending, deleting, paying or changing settings."
        }
        add(Ui.text(this, permDesc, 13f, if (Prefs.permissionMode == "bypass") pal.danger else pal.t2).apply { setPadding(dp(2), 0, dp(2), 0) }, 6)

        add(Ui.label(this, "Cursor"), 4)
        val cur = Ui.card(this)
        cur.addView(CursorPreview(this, pal), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(86)))
        cur.addView(Ui.text(this, "Color", 13.5f, pal.t2, bold = true).apply { setPadding(0, dp(12), 0, dp(8)) })
        val sw1 = Ui.row(this)
        val sw2 = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
        CURSOR_COLORS.forEachIndexed { i, c ->
            (if (i < 5) sw1 else sw2).addView(swatch(c), LinearLayout.LayoutParams(0, dp(40), 1f))
        }
        val customSel = Prefs.cursorColor != 0 && Prefs.cursorColor !in CURSOR_COLORS
        sw2.addView(swatch(if (customSel) Prefs.cursorColor else 1, custom = true), LinearLayout.LayoutParams(0, dp(40), 1f))
        cur.addView(sw1); cur.addView(sw2)
        cur.addView(Ui.divider(this), Ui.lp(this, 12))
        val picSub = if (Prefs.customCursor) "Your picture is the cursor" else "Use your own picture (PNG with a clear background works best)"
        cur.addView(settingRow("Custom cursor", picSub, if (Prefs.customCursor) Ui.text(this, "Remove", 14f, pal.danger, bold = true) else chevron()) {
            if (Prefs.customCursor) {
                java.io.File(filesDir, CursorOverlay.CUSTOM_FILE).delete()
                Prefs.customCursor = false
                CursorOverlay.lookChanged()
                render()
            } else pickCursorPicture()
        })
        add(cur, 6)

        add(Ui.label(this, "Screen glow"), 4)
        val gl = Ui.card(this)
        gl.addView(GlowPreview(this, Prefs.glowOn), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96)))
        gl.addView(settingRow("Glow while the AI works", "Soft light from the screen edges. It goes away on Pause, Take control and when the task ends.",
            Ui.toggle(this, Prefs.glowOn) { Prefs.glowOn = it; EdgeGlow.update(); render() }))
        if (Prefs.glowOn) {
            gl.addView(Ui.text(this, "Color", 13.5f, pal.t2, bold = true).apply { setPadding(0, dp(10), 0, dp(8)) })
            val g1 = Ui.row(this)
            val g2 = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
            EdgeGlow.COLORS.forEachIndexed { i, c ->
                (if (i < 4) g1 else g2).addView(glowSwatch(c), LinearLayout.LayoutParams(0, dp(40), 1f))
            }
            gl.addView(g1); gl.addView(g2)
        }
        add(gl, 12)

        add(Ui.label(this, "Control"), 4)
        add(Ui.text(this, "Turns off by itself after", 13.5f, pal.t2).apply { setPadding(dp(2), 0, 0, 0) }, 2)
        add(Ui.segmented(this, Config.AUTO_OFF_CHOICES.map { "$it" to autoOffLabel(it) }, "${Prefs.autoOffMinutes}", textSize = 12.5f) { k ->
            Prefs.autoOffMinutes = k.toInt()
            if (ModeManager.mode != Mode.OFF) ModeManager.set(ModeManager.mode, "timer changed")
            render()
        }, 6)
        add(Ui.text(this, "Cursor speed", 13.5f, pal.t2).apply { setPadding(dp(2), 0, 0, 0) }, 2)
        add(Ui.segmented(this, listOf("smooth" to "Smooth", "fast" to "Fast", "instant" to "Instant"), Prefs.cursorSpeed, textSize = 12.5f) { k ->
            Prefs.cursorSpeed = k; render()
        }, 6)
        val cc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        cc.addView(settingRow("Show AI cursor", "See where the AI taps (Control only)", Ui.toggle(this, Prefs.showCursor) {
            Prefs.showCursor = it; render()
        }))
        cc.addView(Ui.divider(this))
        cc.addView(settingRow("Auto fix small problems", "Tap again if nothing happened, close popups like \"Not now\". Never presses Allow, OK, Buy or Install.", Ui.toggle(this, Prefs.autoFix) {
            Prefs.autoFix = it; render()
        }))
        cc.addView(Ui.divider(this))
        cc.addView(settingRow("Show activity text", "A short line next to the round button, like \"Opening WhatsApp…\"", Ui.toggle(this, Prefs.activityText) {
            Prefs.activityText = it; ActivityPill.update(); render()
        }))
        cc.addView(Ui.divider(this))
        cc.addView(settingRow("Touch effects", "Ripple on taps, a filling ring on long press, a line on swipes", Ui.toggle(this, Prefs.touchEffects) {
            Prefs.touchEffects = it; render()
        }))
        cc.addView(Ui.divider(this))
        cc.addView(settingRow("Vibrate on AI taps", "A light tick each time", Ui.toggle(this, Prefs.vibrate) {
            Prefs.vibrate = it; render()
        }))
        cc.addView(Ui.divider(this))
        val appsSub = (if (Prefs.appsMode == "pick") "Only ones I pick (${Prefs.allowedApps.size})" else "All apps") +
            " · ${Prefs.blockedApps.size} always blocked"
        cc.addView(settingRow("Allowed apps", appsSub, chevron()) { go("apps") })
        add(cc, 12)

        add(Ui.label(this, "Lock screen"), 4)
        val lc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        lc.addView(settingRow("Allow AI to wake screen", "The AI can turn the screen on. With a PIN, pattern or fingerprint, only you unlock. The AI never enters them.", Ui.toggle(this, Prefs.allowWake) {
            Prefs.allowWake = it; RelayService.stateChanged(); render()
        }))
        if (Prefs.allowWake) {
            lc.addView(Ui.divider(this))
            lc.addView(settingRow("Dismiss swipe lock", "If your phone has no PIN (swipe only), the lock goes away by itself", Ui.toggle(this, Prefs.dismissSwipeLock) {
                Prefs.dismissSwipeLock = it; render()
            }))
        }
        add(lc, 12)

        add(Ui.label(this, "AI tools"), 4)
        val tc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        val nAccess = NotifListener.hasAccess()
        tc.addView(settingRow("Notifications for AI",
            if (!Prefs.notifOn) "Off. The AI can read new notifications only from apps you tick. Codes and bank texts stay hidden."
            else if (!nAccess) "Tap to allow notification access on the phone"
            else "${Prefs.notifApps.size} ${if (Prefs.notifApps.size == 1) "app" else "apps"} ticked · kept in memory only",
            Ui.toggle(this, Prefs.notifOn) {
                Prefs.notifOn = it
                if (!it) NotifListener.clear()
                if (it && !NotifListener.hasAccess()) startActivity(NotifListener.accessIntent())
                render()
            }) { if (Prefs.notifOn && !NotifListener.hasAccess()) startActivity(NotifListener.accessIntent()) })
        if (Prefs.notifOn) {
            tc.addView(Ui.divider(this))
            tc.addView(settingRow("Apps the AI may read", if (Prefs.notifApps.isEmpty()) "None ticked yet" else
                Prefs.notifApps.take(3).joinToString(", ") { appName(it) } + if (Prefs.notifApps.size > 3) " +${Prefs.notifApps.size - 3}" else "",
                chevron()) { pickNotifApps() })
        }
        tc.addView(Ui.divider(this))
        tc.addView(settingRow("Let AI read clipboard", "You see a small notice each time. Passwords, codes and card numbers are never read. Copying text for you always works.",
            Ui.toggle(this, Prefs.clipRead) { Prefs.clipRead = it; render() }))
        tc.addView(Ui.divider(this))
        val media = Media.access()
        tc.addView(settingRow("Let AI see photos and files",
            if (!Prefs.mediaOn) "Off. The AI can look at small previews and share only after you allow each share."
            else when (media) { "all" -> "On · all photos"; "some" -> "On · only photos you picked"; else -> "Tap to give photo access" },
            Ui.toggle(this, Prefs.mediaOn) {
                Prefs.mediaOn = it
                if (it && Media.access() == "none") requestPermissions(Media.permissions(), 3)
                render()
            }) { if (Prefs.mediaOn && Media.access() == "none") requestPermissions(Media.permissions(), 3) })
        if (Prefs.mediaOn) {
            tc.addView(Ui.divider(this))
            tc.addView(settingRow("Hide albums", if (Prefs.hiddenAlbums.isEmpty()) "None hidden" else Prefs.hiddenAlbums.joinToString(", ").take(80),
                chevron()) { pickHiddenAlbums() })
        }
        tc.addView(Ui.divider(this))
        tc.addView(settingRow("Allow schedules to wake the phone",
            if (Prefs.allowWake) "A schedule turns the screen on. With a PIN you have 5 minutes to unlock, or it is skipped."
            else "Needs Allow AI to wake screen (above)", Ui.toggle(this, Prefs.scheduleWake) { Prefs.scheduleWake = it; render() }))
        tc.addView(Ui.divider(this))
        tc.addView(settingRow("Macros and schedules", "${Macros.all().size} macros · ${Schedules.all().size} schedules", chevron()) { go("macros") })
        add(tc, 12)

        add(Ui.label(this, "Battery"), 4)
        val bc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        bc.addView(settingRow("Battery saver when idle", "Checks the link less often when no AI is working. The first command after a long break may take a second longer.", Ui.toggle(this, Prefs.batterySaver) {
            Prefs.batterySaver = it; RelayService.stateChanged(); render()
        }))
        add(bc, 12)

        add(Ui.label(this, "History"), 4)
        val hc = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        val nAll = TaskHistory.all().size
        val mb = TaskHistory.imageBytes() / (1024.0 * 1024.0)
        hc.addView(settingRow("AI tasks on this phone", "$nAll ${if (nAll == 1) "task" else "tasks"} · pictures ${String.format(Locale.US, "%.1f", mb)} MB · only on this phone", null))
        hc.addView(Ui.divider(this))
        hc.addView(settingRow("Save step images", "A small picture after each AI step, for the replay. Banking apps and password screens are hidden.", Ui.toggle(this, Prefs.stepImages) {
            Prefs.stepImages = it; render()
        }))
        hc.addView(Ui.divider(this))
        hc.addView(Ui.text(this, "Keep history", 13.5f, pal.t2).apply { setPadding(0, dp(10), 0, 0) })
        hc.addView(Ui.segmented(this, Prefs.KEEP_CHOICES.map { "$it" to if (it == 1) "1 day" else "$it days" }, "${Prefs.keepDays}", textSize = 12.5f) { k ->
            Prefs.keepDays = k.toInt(); TaskHistory.prune(); render()
        }, Ui.lp(this, 6))
        hc.addView(Ui.button(this, "Clear task history", "danger") {
            AlertDialog.Builder(this)
                .setTitle("Clear task history?")
                .setMessage("This removes the AI task list, step pictures and the Home numbers. It can't be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ -> TaskHistory.clear(); render() }
                .show()
        }, Ui.lp(this, 4))
        add(hc, 12)

        add(Ui.label(this, "Connection"), 4)
        val conn = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        conn.addView(settingRow("Relay server", host(Prefs.relayUrl), null))
        conn.addView(Ui.button(this, "Reconnect now", "ghost") { RelayService.start(this, reconnect = true) }, Ui.lp(this, 4))
        conn.addView(Ui.button(this, "Accessibility settings", "ghost") { openAccessibility() }, Ui.lp(this, 8))
        conn.addView(Ui.button(this, "Unpair this phone", "danger") { unpairDialog() }, Ui.lp(this, 8))
        add(conn, 6)
        add(Ui.text(this, "${Config.APP_NAME} ${Config.VERSION}  ·  logs stay on this phone", 12f, pal.t3).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(16))
        })
    }

    private fun confirmBypass() {
        AlertDialog.Builder(this)
            .setTitle("Turn on Bypass?")
            .setMessage("The AI will not ask you before any step, including sending messages, deleting or changing settings. You can still stop it any time with Off. Passwords, PINs, OTPs and blocked apps stay blocked.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Turn on") { _, _ -> Prefs.permissionMode = "bypass"; render() }
            .show()
    }

    /** One color dot. [c] 0 = Auto (each AI's own color). [custom] opens the color picker. */
    private fun swatch(c: Int, custom: Boolean = false): View {
        val sel = if (custom) Prefs.cursorColor != 0 && Prefs.cursorColor !in CURSOR_COLORS else Prefs.cursorColor == c
        val f = FrameLayout(this)
        val dot = object : View(this) {
            private val pt = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(cv: Canvas) {
                val d = resources.displayMetrics.density
                val cx = width / 2f; val cy = height / 2f
                val r = 15 * d
                if (sel) {
                    pt.style = Paint.Style.STROKE; pt.strokeWidth = 2.5f * d; pt.color = pal.t1
                    cv.drawCircle(cx, cy, r + 4 * d, pt)
                }
                pt.style = Paint.Style.FILL
                when {
                    custom && !sel -> {
                        val cols = intArrayOf(0xFFE5484D.toInt(), 0xFFF5A524.toInt(), 0xFF30A46C.toInt(), 0xFF2B44D6.toInt(), 0xFF8E4EC6.toInt(), 0xFFE5484D.toInt())
                        pt.shader = android.graphics.SweepGradient(cx, cy, cols, null)
                        cv.drawCircle(cx, cy, r, pt); pt.shader = null
                    }
                    c == 0 -> {
                        pt.color = 0xFFD97757.toInt(); cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), 90f, 180f, true, pt)
                        pt.color = 0xFF2B44D6.toInt(); cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), 270f, 180f, true, pt)
                    }
                    else -> { pt.color = c; cv.drawCircle(cx, cy, r, pt) }
                }
                pt.style = Paint.Style.STROKE; pt.strokeWidth = 1f * d; pt.color = pal.line
                cv.drawCircle(cx, cy, r, pt)
                if (c == 0 || custom) {
                    pt.style = Paint.Style.FILL; pt.color = Color.WHITE; pt.textAlign = Paint.Align.CENTER
                    pt.textSize = 11 * d; pt.isFakeBoldText = true
                    cv.drawText(if (custom) "+" else "A", cx, cy + 4 * d, pt)
                }
            }
        }
        f.addView(dot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        f.setOnClickListener {
            if (custom) customColorDialog()
            else { Prefs.cursorColor = c; CursorOverlay.lookChanged(); render() }
        }
        return f
    }

    /** One glow color dot. 0 = AI colours (a soft colour wheel). */
    private fun glowSwatch(c: Int): View {
        val sel = Prefs.glowColor == c
        val dot = object : View(this) {
            private val pt = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(cv: Canvas) {
                val d = resources.displayMetrics.density
                val cx = width / 2f; val cy = height / 2f
                val r = 15 * d
                if (sel) {
                    pt.style = Paint.Style.STROKE; pt.strokeWidth = 2.5f * d; pt.color = pal.t1
                    cv.drawCircle(cx, cy, r + 4 * d, pt)
                }
                pt.style = Paint.Style.FILL
                if (c == 0) {
                    val g = Theme.current.glow
                    val wheel = intArrayOf(g[0], g[1], g[2], g[3], g[4], g[0])
                    pt.shader = android.graphics.SweepGradient(cx, cy, wheel, null)
                    cv.drawCircle(cx, cy, r, pt); pt.shader = null
                } else { pt.color = c; cv.drawCircle(cx, cy, r, pt) }
                pt.style = Paint.Style.STROKE; pt.strokeWidth = 1f * d; pt.color = pal.line
                cv.drawCircle(cx, cy, r, pt)
                if (c == 0) {
                    pt.style = Paint.Style.FILL; pt.color = Color.WHITE; pt.textAlign = Paint.Align.CENTER
                    pt.textSize = 9 * d; pt.isFakeBoldText = true
                    pt.setShadowLayer(2 * d, 0f, 0f, 0x99000000.toInt())
                    cv.drawText("Auto", cx, cy + 3.2f * d, pt)
                    pt.clearShadowLayer()
                }
            }
        }
        val f = FrameLayout(this)
        f.addView(dot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        f.setOnClickListener { Prefs.glowColor = c; render() }
        return f
    }

    private fun customColorDialog() {
        val hsv = FloatArray(3)
        val start = if (Prefs.cursorColor != 0) Prefs.cursorColor else 0xFF2B44D6.toInt()
        Color.colorToHSV(start, hsv)
        var picked = start
        val box = Ui.column(this, 22, 8)
        val preview = View(this)
        val hex = Ui.text(this, "", 14f, pal.t1, mono = true).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        fun update() {
            picked = Color.HSVToColor(hsv)
            preview.background = Ui.bg(this, picked, 12)
            hex.text = String.format("#%06X", 0xFFFFFF and picked)
        }
        fun bar(name: String, max: Int, value: Int, onChange: (Int) -> Unit) {
            box.addView(Ui.text(this, name, 12.5f, pal.t2).apply { setPadding(0, dp(12), 0, 0) })
            box.addView(SeekBar(this).apply {
                this.max = max; progress = value
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) { onChange(v); update() }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            })
        }
        box.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))
        box.addView(hex)
        bar("Color", 360, hsv[0].toInt()) { hsv[0] = it.toFloat() }
        bar("Strength", 100, (hsv[1] * 100).toInt()) { hsv[1] = it / 100f }
        bar("Brightness", 100, (hsv[2] * 100).toInt()) { hsv[2] = it / 100f }
        update()
        AlertDialog.Builder(this)
            .setTitle("Custom cursor color")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Use") { _, _ ->
                Prefs.cursorColor = picked or 0xFF000000.toInt()
                if (Prefs.cursorColor == 0) Prefs.cursorColor = 0xFF000001.toInt()
                CursorOverlay.lookChanged(); render()
            }.show()
    }

    private fun pickCursorPicture() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        try { startActivityForResult(i, REQ_CURSOR) } catch (e: Exception) { toast("No app to pick a picture") }
    }

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CURSOR || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        Thread {
            val ok = try {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val raw = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
                    ?: throw IllegalStateException("not a picture")
                val k = 192f / maxOf(raw.width, raw.height)
                val bmp = if (k < 1f) Bitmap.createScaledBitmap(raw, (raw.width * k).toInt().coerceAtLeast(1), (raw.height * k).toInt().coerceAtLeast(1), true) else raw
                java.io.File(filesDir, CursorOverlay.CUSTOM_FILE).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                true
            } catch (e: Throwable) { false }
            runOnUiThread {
                if (ok) { Prefs.customCursor = true; CursorOverlay.lookChanged(); toast("Custom cursor set") }
                else toast("Could not use that picture")
                render()
            }
        }.start()
    }

    /** Live preview of the cursor with the chosen look. */
    @SuppressLint("ViewConstructor")
    /** A small dark screen showing the edge glow as it will look. */
    private class GlowPreview(ctx: Context, val on: Boolean) : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = android.graphics.Path()
        private val t0 = android.os.SystemClock.uptimeMillis()
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val h = height - 8 * d
            val w = h * 1.9f
            val l = (width - w) / 2f; val t = 4 * d
            val r = RectF(l, t, l + w, t + h)
            fill.color = 0xFF0F0F14.toInt()
            c.drawRoundRect(r, 14 * d, 14 * d, fill)
            clip.reset(); clip.addRoundRect(r, 14 * d, 14 * d, android.graphics.Path.Direction.CW)
            c.save(); c.clipPath(clip); c.translate(l, t)
            val time = (android.os.SystemClock.uptimeMillis() - t0) / 1000f
            EdgeGlow.draw(c, w, h, 16 * d, time, if (on) 1f else 0f)
            c.restore()
            fill.color = 0x66FFFFFF
            fill.textAlign = Paint.Align.CENTER; fill.textSize = 11 * d
            c.drawText(if (on) "AI is working" else "Glow is off", width / 2f, t + h / 2f + 4 * d, fill)
            if (on) postInvalidateDelayed(40)
        }
    }

    private class CursorPreview(ctx: Context, val p: Palette) : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }
        private val path = android.graphics.Path()
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            fill.color = p.surf2; fill.alpha = 255
            c.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 12 * d, 12 * d, fill)
            val col = CursorOverlay.colorFor("Claude")
            val x = width * 0.38f; val y = height * 0.22f
            // trail
            stroke.color = col
            for (i in 0 until 14) {
                val t0 = i / 14f; val t1 = (i + 1) / 14f
                stroke.strokeWidth = (1f + 3.5f * t1) * d
                stroke.alpha = (170 * t1).toInt()
                c.drawLine(x - (1 - t0) * 90 * d, y + (1 - t0) * (1 - t0) * 30 * d, x - (1 - t1) * 90 * d, y + (1 - t1) * (1 - t1) * 30 * d, stroke)
            }
            fill.color = col; fill.alpha = 60
            c.drawCircle(x, y, 13 * d, fill)
            CursorOverlay.drawPointer(c, context, x, y, 1f, 1f, fill, stroke, path)
            tp.textSize = 11 * d
            val tw = tp.measureText("Claude")
            val r = RectF(x + 18 * d, y + 22 * d, x + 18 * d + tw + 16 * d, y + 42 * d)
            fill.color = col; fill.alpha = 255
            c.drawRoundRect(r, 10 * d, 10 * d, fill)
            tp.color = if (CursorOverlay.isLight(col)) 0xFF16161A.toInt() else Color.WHITE
            c.drawText("Claude", r.left + 8 * d, r.top + 14 * d, tp)
        }
    }

    private fun themeCard(pk: Theme.Pack): View {
        val sel = Theme.current.id == pk.id
        val c = Ui.column(this, 12, 12).apply {
            background = Ui.bg(this@MainActivity, pal.surf, 16, if (sel) pal.acc else pal.line)
            if (sel) (background as android.graphics.drawable.GradientDrawable).setStroke(dp(2), pal.acc)
            setOnClickListener { Theme.choose(pk.id); render() }
        }
        c.addView(ThemePreview(this, pk), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(70)))
        val tr = Ui.row(this).apply { setPadding(0, dp(8), 0, 0) }
        tr.addView(Ui.text(this, pk.name, 14.5f, pal.t1, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (pk.id == Theme.GLASS.id) tr.addView(Ui.text(this, "Default", 11f, pal.t3, bold = true))
        c.addView(tr)
        c.addView(Ui.text(this, pk.desc, 12f, pal.t2).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        return c
    }

    /** Live mini screen for an AI theme: glow, island, round button and cursor. */
    @SuppressLint("ViewConstructor")
    private class ThemePreview(ctx: Context, val pk: Theme.Pack) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = android.graphics.Path()
        private val t0 = android.os.SystemClock.uptimeMillis()
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val r = RectF(0f, 0f, w, h)
            fill.shader = null
            fill.color = 0xFF0F0F14.toInt()
            c.drawRoundRect(r, 12 * d, 12 * d, fill)
            clip.reset(); clip.addRoundRect(r, 12 * d, 12 * d, android.graphics.Path.Direction.CW)
            c.save(); c.clipPath(clip)
            val time = (android.os.SystemClock.uptimeMillis() - t0) / 1000f
            EdgeGlow.draw(c, w, h, 12 * d, time, 1f, 0, pk)
            c.restore()
            // island
            val iw = 46 * d; val ih = 12 * d
            fill.color = 0xFF000000.toInt()
            c.drawRoundRect(RectF(w / 2 - iw / 2, 6 * d, w / 2 + iw / 2, 6 * d + ih), ih / 2, ih / 2, fill)
            fill.color = pk.islandAccent
            c.drawCircle(w / 2 + iw / 2 - 7 * d, 6 * d + ih / 2, 2.6f * d, fill)
            // round button (orb) with shine
            val ox = w - 22 * d; val oy = h - 22 * d; val orr = 12 * d
            fill.color = pk.orbInk
            c.drawCircle(ox, oy, orr, fill)
            fill.shader = android.graphics.RadialGradient(ox - orr * 0.35f, oy - orr * 0.4f, orr,
                Color.argb((255 * pk.orbShine).toInt(), 255, 255, 255), Color.TRANSPARENT, android.graphics.Shader.TileMode.CLAMP)
            c.drawCircle(ox, oy, orr, fill)
            fill.shader = null
            fill.color = pk.glow[1]
            c.drawCircle(ox, oy, 3 * d, fill)
            // activity pill
            val pw = 52 * d; val ph = 14 * d
            val pr = RectF(ox - orr - 4 * d - pw, oy - ph / 2, ox - orr - 4 * d, oy + ph / 2)
            fill.color = pk.pillBg
            c.drawRoundRect(pr, ph / 2, ph / 2, fill)
            fill.color = pk.pillFg; fill.alpha = 190
            c.drawRoundRect(RectF(pr.left + 9 * d, pr.centerY() - 1.5f * d, pr.right - 8 * d, pr.centerY() + 1.5f * d), 2 * d, 2 * d, fill)
            fill.alpha = 255
            // cursor dot with ring
            val cx = w * 0.34f; val cy = h * 0.56f
            val col = if (pk.cursor != 0) pk.cursor else 0xFFD97757.toInt()
            fill.color = col; fill.alpha = 60
            c.drawCircle(cx, cy, 9 * d, fill)
            fill.alpha = 255
            c.drawCircle(cx, cy, 3.5f * d, fill)
            postInvalidateDelayed(50)
        }
    }

    private fun styleCard(id: Int, name: String, desc: String): View {
        val sel = Prefs.islandStyle == id
        val c = Ui.column(this, 12, 12).apply {
            background = Ui.bg(this@MainActivity, pal.surf, 16, if (sel) pal.acc else pal.line)
            if (sel) (background as android.graphics.drawable.GradientDrawable).setStroke(dp(2), pal.acc)
            setOnClickListener {
                Prefs.islandStyle = id
                IslandOverlay.styleChanged()
                render()
            }
        }
        c.addView(IslandPreview(this, id, pal), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))
        val tr = Ui.row(this).apply { setPadding(0, dp(8), 0, 0) }
        tr.addView(Ui.text(this, name, 14.5f, pal.t1, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (id == 1) tr.addView(Ui.text(this, "Default", 11f, pal.t3, bold = true))
        c.addView(tr)
        c.addView(Ui.text(this, desc, 12f, pal.t2).apply { maxLines = 2 })
        return c
    }

    /** Small still drawing of each island style for the Settings cards. */
    @SuppressLint("ViewConstructor")
    private class IslandPreview(ctx: Context, val style: Int, val p: Palette) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            paint.style = Paint.Style.FILL
            paint.color = p.surf2
            c.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 12 * d, 12 * d, paint)
            val black = 0xFF0B0B0C.toInt()
            when (style) {
                4 -> {
                    paint.color = black
                    c.drawCircle(cx, cy, 13 * d, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2.5f * d
                    paint.color = p.acc
                    c.drawArc(RectF(cx - 18 * d, cy - 18 * d, cx + 18 * d, cy + 18 * d), -90f, 260f, false, paint)
                    paint.style = Paint.Style.FILL
                    paint.color = 0xFF2A2A2E.toInt()
                    c.drawCircle(cx, cy, 5 * d, paint)
                }
                else -> {
                    val w = 112 * d; val h = 30 * d
                    val r = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
                    paint.color = black
                    c.drawRoundRect(r, h / 2, h / 2, paint)
                    // avatar, camera, status dot
                    paint.color = 0xFFD97757.toInt()
                    c.drawCircle(r.left + 15 * d, cy, 8 * d, paint)
                    paint.color = 0xFF2A2A2E.toInt()
                    c.drawCircle(cx, cy, 5 * d, paint)
                    paint.color = p.acc
                    c.drawCircle(r.right - 15 * d, cy, 4 * d, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeCap = Paint.Cap.ROUND
                    if (style == 2) {
                        paint.strokeWidth = 2f * d
                        paint.color = p.t3
                        c.drawLine(r.left - 14 * d, cy - 6 * d, r.left - 6 * d, cy - 6 * d, paint)
                        c.drawLine(r.left - 18 * d, cy, r.left - 6 * d, cy, paint)
                        c.drawLine(r.right + 6 * d, cy - 6 * d, r.right + 14 * d, cy - 6 * d, paint)
                        c.drawLine(r.right + 6 * d, cy, r.right + 18 * d, cy, paint)
                    }
                    if (style == 5) {
                        paint.style = Paint.Style.FILL
                        for (i in 3 downTo 1) {
                            paint.color = (p.acc and 0x00FFFFFF) or ((22 * (4 - i)) shl 24)
                            val g = i * 3f * d
                            c.drawRoundRect(RectF(r.left - g, r.top - g, r.right + g, r.bottom + g), h / 2 + g, h / 2 + g, paint)
                        }
                        paint.color = black
                        c.drawRoundRect(r, h / 2, h / 2, paint)
                        paint.color = 0xFFD97757.toInt(); c.drawCircle(r.left + 15 * d, cy, 8 * d, paint)
                        paint.color = 0xFF2A2A2E.toInt(); c.drawCircle(cx, cy, 5 * d, paint)
                        paint.color = p.acc; c.drawCircle(r.right - 15 * d, cy, 4 * d, paint)
                        paint.style = Paint.Style.STROKE
                    }
                    if (style == 6) {
                        paint.strokeWidth = 1.6f * d
                        paint.color = p.acc
                        val wp = android.graphics.Path()
                        val half = 26 * d
                        var x = -half
                        while (x <= half) {
                            val fade = 1f - (kotlin.math.abs(x) / half).let { it * it }
                            val yy = r.bottom - 5 * d - 2.4f * d * fade * kotlin.math.sin(x / (5 * d))
                            if (x == -half) wp.moveTo(cx + x, yy) else wp.lineTo(cx + x, yy)
                            x += 1.5f * d
                        }
                        c.drawPath(wp, paint)
                    }
                    if (style == 7) {
                        paint.style = Paint.Style.FILL
                        val bx = r.left + r.width() * 0.62f
                        paint.shader = android.graphics.LinearGradient(bx - 22 * d, r.top, bx + 22 * d, r.bottom,
                            intArrayOf(0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
                        c.save()
                        c.clipPath(android.graphics.Path().apply { addRoundRect(r, h / 2, h / 2, android.graphics.Path.Direction.CW) })
                        c.drawRect(r, paint)
                        c.restore()
                        paint.shader = null
                        paint.style = Paint.Style.STROKE
                    }
                    if (style == 3) {
                        paint.strokeWidth = 2.5f * d
                        paint.color = p.acc
                        val o = RectF(r.left - 3 * d, r.top - 3 * d, r.right + 3 * d, r.bottom + 3 * d)
                        val path = android.graphics.Path().apply { addRoundRect(o, o.height() / 2, o.height() / 2, android.graphics.Path.Direction.CW) }
                        val pm = android.graphics.PathMeasure(path, true)
                        val seg = android.graphics.Path()
                        pm.getSegment(pm.length * 0.05f, pm.length * 0.32f, seg, true)
                        c.drawPath(seg, paint)
                    }
                    paint.style = Paint.Style.FILL
                }
            }
        }
    }

    // ---------------- Allowed apps ----------------
    // ---------------- points 11-15 ----------------
    private fun launcherApps(): List<Pair<String, String>> {
        apps?.let { return it }
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val list = packageManager.queryIntentActivities(i, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
        apps = list
        return list
    }

    private fun pickNotifApps() {
        val list = launcherApps().filter { !Prefs.isBlocked(it.second) }
        val picked = Prefs.notifApps.toMutableSet()
        val checked = BooleanArray(list.size) { list[it].second in picked }
        AlertDialog.Builder(this).setTitle("Apps the AI may read")
            .setMultiChoiceItems(list.map { it.first }.toTypedArray(), checked) { _, i, on ->
                if (on) picked.add(list[i].second) else picked.remove(list[i].second)
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> Prefs.notifApps = picked; render() }
            .show()
    }

    private fun pickHiddenAlbums() {
        val all = (Media.albums() + Prefs.hiddenAlbums).distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
        if (all.isEmpty()) { toast("No albums found yet"); return }
        val hidden = Prefs.hiddenAlbums.toMutableSet()
        val checked = BooleanArray(all.size) { i -> hidden.any { it.equals(all[i], true) } }
        AlertDialog.Builder(this).setTitle("Hide these albums from the AI")
            .setMultiChoiceItems(all.toTypedArray(), checked) { _, i, on ->
                if (on) hidden.add(all[i]) else hidden.removeAll { it.equals(all[i], true) }
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> Prefs.hiddenAlbums = hidden; render() }
            .show()
    }

    private fun saveTaskAsMacro(t: TaskHistory.Task) {
        val (steps, skipped) = Macros.stepsFromTask(t)
        if (steps.length() == 0) { toast("This task has no steps that can be saved"); return }
        val input = Ui.input(this, "Macro name").apply { setText(TaskHistory.titleOf(t).take(40)) }
        val note = if (skipped > 0) "\n\n$skipped step(s) can't be saved (for example typing from an older session)." else ""
        AlertDialog.Builder(this).setTitle("Save as macro")
            .setMessage("${steps.length()} steps. Taps on buttons with text are saved by their text, so the macro still works if the screen moves.$note")
            .setView(padded(input))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                try {
                    Macros.save(input.text.toString(), emptyList(), steps, false)
                    toast("Macro saved"); go("macros")
                } catch (e: CmdError) { toast(e.message ?: "Could not save") }
            }.show()
    }

    private fun macrosScreen() {
        val back = Ui.row(this).apply { setPadding(0, dp(8), 0, 0); setOnClickListener { go("activity") } }
        back.addView(Ui.text(this, "‹  Activity", 15f, pal.acc, bold = true))
        content.addView(back)
        title("Macros", "Saved tasks you can run again with one tap, or ask your AI to run. Long press a task in Activity to save one.")
        val macros = Macros.all()
        if (macros.isEmpty()) {
            add(Ui.text(this, "No macros yet. Ask your AI to save one, or long press a task in Activity.", 13.5f, pal.t3).apply { setPadding(dp(4), 0, 0, 0) }, 4)
        } else {
            val now = System.currentTimeMillis()
            for (m in macros) {
                val c = Ui.card(this)
                c.addView(Ui.text(this, m.name, 15f, pal.t1, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                val last = if (m.lastRun == 0L) "never run" else "last run ${TaskHistory.ago(m.lastRun, now)} · ${m.lastResult}"
                c.addView(Ui.text(this, "${m.steps.length()} steps · $last" + if (m.askBeforeRun) " · asks first" else "", 12.5f, pal.t2)
                    .apply { maxLines = 2; setPadding(0, dp(2), 0, 0) })
                val row = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
                row.addView(Ui.button(this, "Run", "accent") {
                    if (ModeManager.mode != Mode.CONTROL) { toast("Turn on Control first"); return@button }
                    toast("Running ${m.name}")
                    CommandExecutor.runLocal(m.id) { res -> handler.post { toast("${m.name}: $res") } }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                row.addView(Ui.button(this, "Schedule", "ghost") { scheduleDialog(m) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
                row.addView(Ui.button(this, "Edit", "ghost") { macroOptions(m) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
                c.addView(row)
                add(c, 8)
            }
        }
        add(Ui.label(this, "Schedules"), 18)
        add(Ui.text(this, "A schedule runs a saved macro at a set time. It can't start a new AI chat. Control must be on at that time.", 12.5f, pal.t2)
            .apply { setPadding(dp(4), 0, dp(4), 0) }, 2)
        val list = Schedules.all()
        if (list.isEmpty()) {
            add(Ui.text(this, "No schedules yet.", 13.5f, pal.t3).apply { setPadding(dp(4), 0, 0, 0) }, 6)
        } else {
            val c = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
            list.forEachIndexed { i, sc ->
                if (i > 0) c.addView(Ui.divider(this))
                val name = Macros.find(sc.macroId)?.name ?: "(deleted macro)"
                val days = if (sc.days.size == 7) "every day" else sc.daysText()
                val sub = "$days" + (if (sc.lastRun > 0) " · last: ${sc.lastResult}" else "")
                c.addView(settingRow("$name at ${sc.timeText()}", sub, Ui.toggle(this, sc.enabled) { on -> Schedules.setEnabled(sc, on) }) {
                    AlertDialog.Builder(this).setTitle("Delete this schedule?").setMessage("$name at ${sc.timeText()}, $days")
                        .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ -> Schedules.delete(sc.id) }.show()
                })
            }
            add(c, 6)
        }
        content.addView(Ui.spacer(this, 16))
    }

    private fun macroOptions(m: Macros.Macro) {
        val opts = arrayOf("Rename", if (m.askBeforeRun) "Don't ask before running" else "Ask before running", "Edit steps", "Delete")
        AlertDialog.Builder(this).setTitle(m.name).setItems(opts) { _, w ->
            when (w) {
                0 -> {
                    val input = Ui.input(this, "Name").apply { setText(m.name) }
                    AlertDialog.Builder(this).setTitle("Rename").setView(padded(input)).setNegativeButton("Cancel", null)
                        .setPositiveButton("Save") { _, _ ->
                            val n = input.text.toString().trim().take(60)
                            if (n.isNotEmpty()) Macros.update(m) { it.name = n }
                        }.show()
                }
                1 -> Macros.update(m) { it.askBeforeRun = !it.askBeforeRun }
                2 -> editSteps(m)
                3 -> AlertDialog.Builder(this).setTitle("Delete ${m.name}?").setMessage("Its schedules are deleted too.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ -> Macros.delete(m.id) }.show()
            }
        }.show()
    }

    private fun stepLabel(st: JSONObject): String {
        val a = st.optJSONObject("args") ?: JSONObject()
        return when (st.optString("tool")) {
            "tap_text" -> "Tap \"${a.optString("text").take(40)}\""
            "tap" -> "Tap at ${a.optInt("x")}, ${a.optInt("y")}"
            "long_press" -> "Long press"
            "type_text" -> "Type text"
            "open_app" -> "Open ${a.optString("name").take(30)}"
            "press_key" -> "Press ${a.optString("key")}"
            "scroll" -> "Scroll ${a.optString("direction")}"
            "swipe" -> "Swipe"
            "wait_for_text" -> "Wait for \"${a.optString("text").take(30)}\""
            else -> st.optString("tool")
        }
    }

    private fun editSteps(m: Macros.Macro) {
        val n = m.steps.length()
        val labels = (0 until n).map { "${it + 1}. ${stepLabel(m.steps.optJSONObject(it) ?: JSONObject())}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Steps · tap one to move or remove").setItems(labels) { _, i ->
            AlertDialog.Builder(this).setTitle(labels[i]).setItems(arrayOf("Move up", "Move down", "Remove")) { _, w ->
                val list = (0 until n).map { m.steps.getJSONObject(it) }.toMutableList()
                when (w) {
                    0 -> if (i > 0) java.util.Collections.swap(list, i, i - 1)
                    1 -> if (i < n - 1) java.util.Collections.swap(list, i, i + 1)
                    2 -> { if (n <= 1) { toast("A macro needs at least one step"); return@setItems }; list.removeAt(i) }
                }
                Macros.update(m) { it.steps = JSONArray().apply { list.forEach { o -> put(o) } } }
                editSteps(m)
            }.show()
        }.setPositiveButton("Done", null).show()
    }

    private fun scheduleDialog(m: Macros.Macro) {
        android.app.TimePickerDialog(this, { _, h, mi ->
            val names = arrayOf("Every day", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Only once (next time)")
            val keys = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
            val checked = BooleanArray(names.size)
            AlertDialog.Builder(this).setTitle("Which days?")
                .setMultiChoiceItems(names, checked) { _, i, on -> checked[i] = on }
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    try {
                        val days = when {
                            checked[0] -> Schedules.DAYS
                            else -> keys.filterIndexed { i, _ -> checked[i + 1] }
                        }
                        val date = if (days.isEmpty()) {
                            val c = java.util.Calendar.getInstance()
                            c.set(java.util.Calendar.HOUR_OF_DAY, h); c.set(java.util.Calendar.MINUTE, mi); c.set(java.util.Calendar.SECOND, 0)
                            if (c.timeInMillis <= System.currentTimeMillis()) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
                            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.time)
                        } else ""
                        Schedules.create(m.id, h, mi, days, date)
                        toast("Schedule saved")
                        render()
                    } catch (e: CmdError) { toast(e.message ?: "Could not save") }
                }.show()
        }, 7, 30, true).show()
    }

    private fun loadApps() {
        Thread {
            val pm = packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val list = pm.queryIntentActivities(i, 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .filter { it.second != packageName }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
            runOnUiThread { apps = list; if (tab == "apps") render() }
        }.start()
    }

    private fun appsScreen() {
        val back = Ui.row(this).apply {
            setPadding(0, dp(8), 0, 0)
            setOnClickListener { go("settings") }
        }
        back.addView(Ui.text(this, "‹  Settings", 15f, pal.acc, bold = true))
        content.addView(back)
        title("Allowed apps", "Which apps the AI may see and use.")
        add(Ui.segmented(this, listOf("all" to "All apps", "pick" to "Only ones I pick"), Prefs.appsMode) { k ->
            Prefs.appsMode = k
            render()
        }, 8)

        if (Prefs.appsMode == "pick") {
            add(Ui.label(this, "Allowed (${Prefs.allowedApps.size})"), 4)
            val list = apps
            val c = Ui.card(this).apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
            if (list == null) {
                c.addView(Ui.text(this, "Loading apps…", 13.5f, pal.t3).apply { setPadding(0, dp(10), 0, dp(10)) })
                loadApps()
            } else {
                var first = true
                for ((name, pkg) in list) {
                    if (Prefs.isBlocked(pkg)) continue
                    if (!first) c.addView(Ui.divider(this))
                    first = false
                    val on = pkg in Prefs.allowedApps
                    c.addView(settingRow(name, null, Ui.toggle(this, on) { now ->
                        Prefs.allowedApps = if (now) Prefs.allowedApps + pkg else Prefs.allowedApps - pkg
                        render()
                    }))
                }
            }
            add(c, 6)
            add(Ui.text(this, "The home screen and keyboard always work.", 12f, pal.t3).apply { setPadding(dp(4), 0, 0, 0) }, 6)
        }

        add(Ui.label(this, "Always blocked"), 4)
        val bl = Ui.card(this)
        val blocked = Prefs.blockedApps.sorted()
        blocked.forEachIndexed { i, pkg ->
            if (i > 0) bl.addView(Ui.divider(this))
            val r = Ui.row(this).apply { setPadding(0, dp(6), 0, dp(6)) }
            val col = Ui.column(this)
            col.addView(Ui.text(this, appName(pkg), 14f, pal.t1, bold = true))
            col.addView(Ui.text(this, pkg, 11.5f, pal.t3, mono = true))
            r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(Ui.button(this, "Remove", "link") {
                Prefs.blockedApps = Prefs.blockedApps - pkg
                render()
            })
            bl.addView(r)
        }
        bl.addView(Ui.text(this, "Any app whose package name contains \"bank\" is blocked too.", 12.5f, pal.t2).apply { setPadding(0, dp(8), 0, 0) })
        val addRow = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
        val pkgInput: EditText = Ui.input(this, "Package name, e.g. com.example.app")
        addRow.addView(pkgInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addRow.addView(Ui.button(this, "Add", "primary") {
            val p = pkgInput.text.toString().trim()
            if (p.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
                Prefs.blockedApps = Prefs.blockedApps + p
                render()
            } else toast("That doesn't look like a package name")
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(46)).apply { marginStart = dp(8) })
        bl.addView(addRow)
        bl.addView(Ui.button(this, "Reset to default list", "link") {
            Prefs.blockedApps = Config.DEFAULT_BLOCKED.toSet()
            render()
        })
        add(bl, 6)
        content.addView(Ui.spacer(this, 16))
    }

    private fun appName(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        "Not installed"
    }

    private fun unpairDialog() {
        AlertDialog.Builder(this)
            .setTitle("Unpair this phone?")
            .setMessage("AIs lose access to this phone. To use it again you need a new setup code from the server.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unpair") { _, _ ->
                ModeManager.set(Mode.OFF, "unpaired")
                RelayService.rpc("unpair") { _, _ ->
                    SecureStore.clear()
                    Prefs.clearLink()
                    RelayService.stop(this)
                    tab = "home"
                    render()
                }
            }.show()
    }

    // ---------------- Pairing ----------------
    private fun pairScreen() {
        val lr = Ui.row(this).apply { setPadding(dp(2), dp(24), 0, 0) }
        lr.addView(Ui.logo(this, 52), LinearLayout.LayoutParams(dp(52), dp(52)))
        content.addView(lr)
        title("Pair this phone", "Use the setup code from your server (valid 10 minutes, one time).")
        val c = Ui.card(this)
        c.addView(Ui.text(this, "Relay address", 12.5f, pal.t2))
        val relay = Ui.input(this, Config.DEFAULT_RELAY).apply { setText(Prefs.relayUrl.ifEmpty { Config.DEFAULT_RELAY }) }
        c.addView(relay, Ui.lp(this, 6))
        c.addView(Ui.text(this, "Setup code", 12.5f, pal.t2).apply { setPadding(0, dp(14), 0, 0) })
        val code = Ui.input(this, "6 digits", number = true)
        c.addView(code, Ui.lp(this, 6))
        val msg: TextView = Ui.text(this, "", 12.5f, pal.danger)
        c.addView(msg, Ui.lp(this, 8))
        val btn = Ui.button(this, "Pair", "primary") {}
        btn.setOnClickListener {
            val url = relay.text.toString().trim().trimEnd('/')
            val digits = code.text.toString().filter { it.isDigit() }
            when {
                !url.startsWith("https://") -> msg.text = "The address must start with https://"
                url.contains("example.com") -> msg.text = "Put your own relay address here."
                digits.length != 6 -> msg.text = "The setup code has 6 digits."
                else -> {
                    msg.text = ""
                    btn.isEnabled = false
                    btn.text = "Pairing…"
                    pair(url, digits) { err ->
                        btn.isEnabled = true
                        btn.text = "Pair"
                        if (err != null) msg.text = err else { tab = "home"; render() }
                    }
                }
            }
        }
        c.addView(btn, Ui.lp(this, 6))
        add(c)
        add(Ui.text(this, "After pairing, the mode is Off. Nothing can control the phone until you switch it on.", 12.5f, pal.t2).apply {
            setPadding(dp(4), 0, 0, 0)
        })
    }

    private fun pair(url: String, code: String, done: (String?) -> Unit) {
        Thread {
            val err: String? = try {
                val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
                val body = JSONObject().put("code", code).put("device_name", Build.MODEL).toString()
                    .toRequestBody("application/json".toMediaType())
                client.newCall(Request.Builder().url("$url/phone/pair").post(body).build()).execute().use { res ->
                    val text = res.body?.string() ?: ""
                    val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
                    when {
                        res.isSuccessful && json.optString("token").isNotEmpty() -> {
                            SecureStore.saveToken(json.getString("token"))
                            Prefs.relayUrl = url
                            Prefs.mcpUrl = json.optString("mcp_url")
                            null
                        }
                        res.code == 429 -> "Too many tries. Wait a minute."
                        res.code == 400 -> "The setup code is wrong or expired. Make a new one on the server."
                        else -> "The relay answered ${res.code}. Check the address."
                    }
                }
            } catch (e: Exception) {
                "Could not reach the relay: ${e.message ?: "network error"}"
            }
            runOnUiThread {
                if (err == null) RelayService.start(this)
                done(err)
            }
        }.start()
    }
}
