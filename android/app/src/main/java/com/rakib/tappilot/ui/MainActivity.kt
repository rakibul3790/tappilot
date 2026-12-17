package com.rakib.tappilot.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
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
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.rakib.tappilot.ActivityLog
import com.rakib.tappilot.Config
import com.rakib.tappilot.Mode
import com.rakib.tappilot.ModeManager
import com.rakib.tappilot.PhoneAccessibilityService
import com.rakib.tappilot.Prefs
import com.rakib.tappilot.RelayService
import com.rakib.tappilot.SecureStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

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

    private val refresher: () -> Unit = { if (tab == "home" || tab == "activity") render() }
    private val ticker = object : Runnable {
        override fun run() {
            if (tab == "home" || (tab == "connect" && aiCode != null)) render()
            handler.postDelayed(this, if (tab == "connect") 1000L else 15_000L)
        }
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsets.CONSUMED
        }
        scroll = ScrollView(this)
        content = Ui.column(this, 20, 12)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        nav = Ui.row(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(nav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        // Only after setContentView: before that the window has no decor view and this crashes on Android 15.
        window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
    }

    override fun onResume() {
        super.onResume()
        ModeManager.addListener(refresher)
        RelayService.addListener(refresher)
        ActivityLog.addListener(refresher)
        if (SecureStore.hasToken()) RelayService.start(this)
        handler.post(ticker)
        render()
    }

    override fun onPause() {
        ModeManager.removeListener(refresher)
        RelayService.removeListener(refresher)
        ActivityLog.removeListener(refresher)
        handler.removeCallbacks(ticker)
        super.onPause()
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
            else -> homeScreen()
        }
    }

    private fun buildNav() {
        nav.removeAllViews()
        for ((key, label) in listOf("home" to "Home", "connect" to "Connect", "activity" to "Activity", "settings" to "Settings")) {
            val t = Ui.text(this, label, 13f, if (key == tab) Ui.ACC else Ui.T2, bold = key == tab).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener {
                    tab = key
                    if (key == "connect") loadAis()
                    scroll.scrollTo(0, 0)
                    render()
                }
            }
            nav.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun title(s: String, sub: String? = null) {
        content.addView(Ui.text(this, s, 22f, Ui.T1, bold = true).apply { setPadding(dp(4), dp(8), 0, 0) })
        if (sub != null) content.addView(Ui.text(this, sub, 13f, Ui.T2).apply { setPadding(dp(4), dp(4), 0, 0) })
    }

    private fun add(v: View, top: Int = 12) = content.addView(v, Ui.lp(this, top))

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun host(url: String) = url.removePrefix("https://").removePrefix("http://")

    // ---------------- Home ----------------
    private fun homeScreen() {
        title(Config.APP_NAME)
        val status = Ui.card(this)
        val online = RelayService.connected
        val head = Ui.row(this)
        head.addView(View(this).apply { background = Ui.bg(this@MainActivity, if (online) Ui.OK else Ui.AMBER, 5) },
            LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) })
        head.addView(Ui.text(this, if (online) "Connected" else "Offline, trying again…", 15f, Ui.T1, bold = true))
        status.addView(head)
        status.addView(Ui.text(this, "Relay  ·  ${host(Prefs.relayUrl)}", 12.5f, Ui.T2).apply { setPadding(0, dp(8), 0, 0) })
        ActivityLog.lastAiUse()?.let {
            val mins = (System.currentTimeMillis() - it.time) / 60_000
            status.addView(Ui.text(this, "${it.ai}  ·  last command ${if (mins < 1) "just now" else "$mins min ago"}", 12.5f, Ui.T2))
        }
        if (!online) RelayService.lastError?.let { status.addView(Ui.text(this, it, 12f, Ui.AMBER)) }
        add(status)

        val modeHead = Ui.row(this)
        modeHead.addView(Ui.label(this, "Mode"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (ModeManager.offAt > 0) {
            val left = ((ModeManager.offAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1
            modeHead.addView(Ui.text(this, "Off after $left min", 12f, Ui.T3).apply { setPadding(0, dp(20), dp(4), 0) })
        }
        add(modeHead, 0)
        val seg = Ui.row(this).apply {
            background = Ui.bg(this@MainActivity, Color.WHITE, 16, Ui.LINE)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        for (m in Mode.values()) {
            val selected = ModeManager.mode == m
            val color = when (m) { Mode.OFF -> Ui.T1; Mode.VIEW -> Ui.AMBER; Mode.CONTROL -> Ui.ACC }
            val t = Ui.text(this, m.label, 13.5f, if (selected) Color.WHITE else Ui.T2, bold = selected).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(11), 0, dp(11))
                if (selected) background = Ui.bg(this@MainActivity, color, 12)
                setOnClickListener { chooseMode(m) }
            }
            seg.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        add(seg, 8)
        val explain = when (ModeManager.mode) {
            Mode.OFF -> "AI can't see or do anything."
            Mode.VIEW -> "AI can see the screen but can't tap or type."
            Mode.CONTROL -> "AI can tap and type. Important actions ask you first."
        }
        add(Ui.text(this, explain, 12.5f, Ui.T2).apply { setPadding(dp(4), 0, 0, 0) }, 6)
        if (ModeManager.mode != Mode.OFF) {
            add(Ui.button(this, "Stop now", "danger") { ModeManager.set(Mode.OFF) })
        }

        permissionCard()?.let { add(it, 16) }

        val log = ActivityLog.all().take(5)
        add(Ui.label(this, "Recent"), 4)
        if (log.isEmpty()) add(Ui.text(this, "Nothing yet.", 13f, Ui.T3).apply { setPadding(dp(4), 0, 0, 0) }, 4)
        else {
            val c = Ui.card(this)
            log.forEach { c.addView(logRow(it)) }
            add(c, 6)
        }
    }

    private fun chooseMode(m: Mode) {
        if (m != Mode.OFF && PhoneAccessibilityService.instance == null) {
            toast("Turn on the Accessibility service first")
            openAccessibility()
            return
        }
        ModeManager.set(m)
    }

    private fun accessibilityOn() = PhoneAccessibilityService.instance != null
    private fun notificationsOn() = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun batteryOk() = getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName)

    private fun permissionCard(): View? {
        if (accessibilityOn() && notificationsOn() && batteryOk()) return null
        val c = Ui.card(this).apply { background = Ui.bg(this@MainActivity, Ui.AMBER_BG, 18) }
        c.addView(Ui.text(this, "Finish setup", 15f, Ui.T1, bold = true))
        if (!accessibilityOn()) {
            c.addView(permRow("Accessibility service", "Needed to see the screen and tap.", "Turn on") { openAccessibility() })
            c.addView(Ui.text(this, "Greyed out? App info → ⋮ (top right) → Allow restricted settings, then try again.", 12f, Ui.T2))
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
        col.addView(Ui.text(this, name, 14f, Ui.T1, bold = true))
        col.addView(Ui.text(this, desc, 12f, Ui.T2))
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
        val r = Ui.row(this).apply { setPadding(0, dp(7), 0, dp(7)) }
        r.addView(Ui.text(this, timeFmt.format(Date(e.time)), 12f, Ui.T3), LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT))
        val col = Ui.column(this)
        col.addView(Ui.text(this, e.tool, 12.5f, Ui.T1, mono = true))
        col.addView(Ui.text(this, e.detail, 12f, Ui.T2))
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val (word, color) = when (e.result) {
            ActivityLog.Result.OK -> (e.ai ?: "done") to Ui.OK
            ActivityLog.Result.DENIED -> "denied" to Ui.DANGER
            ActivityLog.Result.BLOCKED -> "blocked" to Ui.DANGER
            ActivityLog.Result.FAILED -> "failed" to Ui.AMBER
            ActivityLog.Result.INFO -> "" to Ui.T3
        }
        r.addView(Ui.text(this, word, 11.5f, color).apply { gravity = Gravity.END })
        return r
    }

    // ---------------- Connect ----------------
    private fun connectScreen() {
        val mcp = Prefs.mcpUrl.ifEmpty { Prefs.relayUrl + "/mcp" }
        title("Connect an AI", "Each AI gets its own access. Remove it any time.")
        val paired = Ui.card(this)
        paired.addView(Ui.text(this, "This phone is paired", 14f, Ui.T1, bold = true))
        paired.addView(Ui.text(this, host(Prefs.relayUrl), 12.5f, Ui.T2))
        add(paired)

        add(Ui.label(this, "1  Add this server in your AI app"), 4)
        val s1 = Ui.card(this)
        s1.addView(Ui.text(this, mcp, 13f, Ui.T1, mono = true))
        s1.addView(Ui.button(this, "Copy address", "ghost") { copy("MCP address", mcp, false) }, Ui.lp(this, 10))
        qr(mcp)?.let { bmp ->
            s1.addView(ImageView(this).apply { setImageBitmap(bmp) }, LinearLayout.LayoutParams(dp(180), dp(180)).apply {
                topMargin = dp(10); gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        s1.addView(Ui.text(this, "Claude: Settings → Connectors → Add custom connector", 12f, Ui.T2).apply { setPadding(0, dp(8), 0, 0) })
        add(s1, 6)

        add(Ui.label(this, "2  When it asks to sign in, enter this code"), 4)
        val s2 = Ui.card(this)
        val code = aiCode
        val left = (aiCodeUntil - System.currentTimeMillis()) / 1000
        if (code != null && left > 0) {
            s2.addView(Ui.text(this, code.take(3) + " " + code.drop(3), 30f, Ui.T1, mono = true).apply { gravity = Gravity.CENTER })
            s2.addView(Ui.text(this, "One-time use · expires in %d:%02d".format(left / 60, left % 60), 12.5f, Ui.AMBER).apply { gravity = Gravity.CENTER })
        } else {
            aiCode = null
            s2.addView(Ui.button(this, "Get sign-in code", "primary") { newAiCode() })
        }
        add(s2, 6)

        add(Ui.label(this, "3  Name it and allow"), 4)
        add(Ui.text(this, "A popup on this phone shows the AI's name. Tap Allow only if you just added it.", 12.5f, Ui.T2).apply {
            setPadding(dp(4), 0, 0, 0)
        }, 4)

        val listHead = Ui.row(this)
        listHead.addView(Ui.label(this, "AI access"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        listHead.addView(Ui.button(this, "Refresh", "link") { loadAis() })
        add(listHead, 4)
        val list = Ui.card(this)
        val ais = aiList
        when {
            aiListError != null -> list.addView(Ui.text(this, aiListError!!, 13f, Ui.AMBER))
            ais == null -> list.addView(Ui.text(this, "Loading…", 13f, Ui.T3))
            ais.length() == 0 -> list.addView(Ui.text(this, "No AI connected yet.", 13f, Ui.T3))
            else -> for (i in 0 until ais.length()) list.addView(aiRow(ais.getJSONObject(i)))
        }
        add(list, 6)
        add(Ui.button(this, "App can't sign in? Create an access key instead", "link") { createKeyDialog() }, 8)
    }

    private fun aiRow(ai: JSONObject): View {
        val r = Ui.row(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        val col = Ui.column(this)
        val name = ai.optString("name")
        col.addView(Ui.text(this, name, 14f, Ui.T1, bold = true).apply { setOnClickListener { renameDialog(ai) } })
        val last = ai.optDouble("last_used", 0.0)
        val kind = if (ai.optString("kind") == "key") "access key" else "signed in"
        val used = if (last > 0) "last used " + SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date((last * 1000).toLong())) else "not used yet"
        col.addView(Ui.text(this, "$kind · $used", 12f, Ui.T2))
        r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(Ui.button(this, "Remove", "ghost") {
            AlertDialog.Builder(this)
                .setTitle("Remove $name?")
                .setMessage("It loses access right away.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    RelayService.rpc("revoke_ai", JSONObject().put("id", ai.optString("id"))) { _, err ->
                        if (err != null) toast(err) else loadAis()
                    }
                }.show()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
        return r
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
        box.addView(Ui.text(this, "Address", 12f, Ui.T2))
        box.addView(Ui.text(this, mcp, 13f, Ui.T1, mono = true).apply { setTextIsSelectable(true) })
        box.addView(Ui.text(this, "Header", 12f, Ui.T2).apply { setPadding(0, dp(10), 0, 0) })
        box.addView(Ui.text(this, "Authorization: Bearer $key", 13f, Ui.T1, mono = true).apply { setTextIsSelectable(true) })
        box.addView(Ui.text(this, "Shown only now. If it leaks, remove $name and make a new key.", 12f, Ui.AMBER).apply {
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
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m.get(x, y)) Ui.T1 else Color.WHITE
        Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) {
        null
    }

    // ---------------- Activity ----------------
    private fun activityScreen() {
        title("Activity", "What AIs did on this phone. Kept on this phone only.")
        val all = ActivityLog.all()
        if (all.isEmpty()) {
            add(Ui.text(this, "Nothing yet.", 13f, Ui.T3).apply { setPadding(dp(4), 0, 0, 0) })
            return
        }
        val c = Ui.card(this)
        all.forEach { c.addView(logRow(it)) }
        add(c)
    }

    // ---------------- Settings ----------------
    private fun settingsScreen() {
        title("Settings")
        add(Ui.label(this, "Control turns off by itself after"), 4)
        val choices = Ui.row(this)
        for (mins in Config.AUTO_OFF_CHOICES) {
            val sel = Prefs.autoOffMinutes == mins
            val t = Ui.text(this, if (mins == 0) "Never" else "$mins min", 13f, if (sel) Color.WHITE else Ui.T2, bold = sel).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                background = if (sel) Ui.bg(this@MainActivity, Ui.T1, 14) else Ui.bg(this@MainActivity, Color.WHITE, 14, Ui.LINE)
                setOnClickListener {
                    Prefs.autoOffMinutes = mins
                    if (ModeManager.mode != Mode.OFF) ModeManager.set(ModeManager.mode, "timer changed")
                    render()
                }
            }
            choices.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        }
        add(choices, 6)

        add(Ui.label(this, "Blocked apps (AI can never see or use them)"), 8)
        val bl = Ui.card(this)
        val blocked = Prefs.blockedApps.sorted()
        for (pkg in blocked) {
            val r = Ui.row(this).apply { setPadding(0, dp(4), 0, dp(4)) }
            val col = Ui.column(this)
            col.addView(Ui.text(this, appName(pkg), 13.5f, Ui.T1))
            col.addView(Ui.text(this, pkg, 11f, Ui.T3, mono = true))
            r.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(Ui.button(this, "Remove", "link") {
                Prefs.blockedApps = Prefs.blockedApps - pkg
                render()
            })
            bl.addView(r)
        }
        bl.addView(Ui.text(this, "Any app whose package name contains \"bank\" is blocked too.", 12f, Ui.T2).apply { setPadding(0, dp(6), 0, 0) })
        val addRow = Ui.row(this).apply { setPadding(0, dp(10), 0, 0) }
        val pkgInput: EditText = Ui.input(this, "Package name, e.g. com.example.app")
        addRow.addView(pkgInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addRow.addView(Ui.button(this, "Add", "primary") {
            val p = pkgInput.text.toString().trim()
            if (p.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
                Prefs.blockedApps = Prefs.blockedApps + p
                render()
            } else toast("That doesn't look like a package name")
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
        bl.addView(addRow)
        bl.addView(Ui.button(this, "Reset to default list", "link") {
            Prefs.blockedApps = Config.DEFAULT_BLOCKED.toSet()
            render()
        })
        add(bl, 6)

        add(Ui.label(this, "Connection"), 8)
        val conn = Ui.card(this)
        conn.addView(Ui.text(this, "Relay server", 13.5f, Ui.T1, bold = true))
        conn.addView(Ui.text(this, host(Prefs.relayUrl), 12.5f, Ui.T2))
        conn.addView(Ui.button(this, "Reconnect now", "ghost") { RelayService.start(this, reconnect = true) }, Ui.lp(this, 10))
        conn.addView(Ui.button(this, "Accessibility settings", "ghost") { openAccessibility() }, Ui.lp(this, 8))
        conn.addView(Ui.button(this, "Unpair this phone", "danger") { unpairDialog() }, Ui.lp(this, 8))
        add(conn, 6)
        add(Ui.text(this, "${Config.APP_NAME} ${Config.VERSION}  ·  logs stay on this phone", 12f, Ui.T3).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(12))
        })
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
        title("Pair this phone", "Use the setup code from your server (valid 10 minutes, one time).")
        val c = Ui.card(this)
        c.addView(Ui.text(this, "Relay address", 12.5f, Ui.T2))
        val relay = Ui.input(this, Config.DEFAULT_RELAY).apply { setText(Prefs.relayUrl.ifEmpty { Config.DEFAULT_RELAY }) }
        c.addView(relay, Ui.lp(this, 6))
        c.addView(Ui.text(this, "Setup code", 12.5f, Ui.T2).apply { setPadding(0, dp(14), 0, 0) })
        val code = Ui.input(this, "6 digits", number = true)
        c.addView(code, Ui.lp(this, 6))
        val msg: TextView = Ui.text(this, "", 12.5f, Ui.DANGER)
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
        add(Ui.text(this, "After pairing, the mode is Off. Nothing can control the phone until you switch it on.", 12.5f, Ui.T2).apply {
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
