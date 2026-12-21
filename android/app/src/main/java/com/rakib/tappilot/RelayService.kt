package com.rakib.tappilot

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Foreground service that keeps the WebSocket to the relay open and reconnects with backoff. */
class RelayService : Service() {

    private val client = OkHttpClient.Builder()
        // No built-in ping: the app pings itself, every 25 s while in use and every 120 s when idle.
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private val reconnectTask = Runnable { connect() }
    @Volatile private var ws: WebSocket? = null
    @Volatile private var generation = 0
    private var backoffSeconds = 1
    private val rpcs = ConcurrentHashMap<String, (JSONObject?, String?) -> Unit>()
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastRx = 0L
    private val pingTask = object : Runnable {
        override fun run() {
            if (instance !== this@RelayService) return
            handler.removeCallbacks(this)
            tick()
            handler.postDelayed(this, if (linkState == "active") 25_000L else 120_000L)
        }
    }

    /** Point 10: link check; switches between active and idle and tells the relay. */
    private fun tick() {
        val now = if (isActive()) "active" else "idle"
        if (now != linkState) {
            linkState = now
            sendState()
        }
        PhoneAccessibilityService.instance?.setLight(now == "idle" && Prefs.batterySaver)
        if (!connected) return
        val gen = generation
        val sentAt = android.os.SystemClock.elapsedRealtime()
        if (!sendRaw(JSONObject().put("type", "ping").put("t", System.currentTimeMillis()))) return
        // No answer in 20 s: the link is dead even if the socket looks open. Reconnect.
        handler.postDelayed({
            if (gen == generation && connected && lastRx < sentAt) ws?.cancel()
        }, 20_000L)
    }
    private val modeListener: () -> Unit = {
        Notifications.refresh(this)
        sendState()
        changed()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val n = Notifications.status(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifications.ID_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifications.ID_STATUS, n)
        }
        ModeManager.addListener(modeListener)
        watchNetwork()
        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("reconnect", false) == true || (ws == null && !connected)) connect()
        return START_STICKY
    }

    override fun onDestroy() {
        ModeManager.removeListener(modeListener)
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } }
        handler.removeCallbacks(reconnectTask)
        handler.removeCallbacks(pingTask)
        PhoneAccessibilityService.instance?.setLight(false)
        CommandExecutor.denyPending()
        generation++
        ws?.close(1000, "service stopped")
        ws = null
        connected = false
        instance = null
        failRequests()
        changed()
        super.onDestroy()
    }

    private fun watchNetwork() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Network is back: try now instead of waiting for the backoff.
                handler.post { if (instance === this@RelayService && ws == null && !connected) { backoffSeconds = 1; connect() } }
            }
        }
        getSystemService(ConnectivityManager::class.java)!!.registerDefaultNetworkCallback(cb)
        netCallback = cb
    }

    private fun failRequests() {
        for (id in rpcs.keys) rpcs.remove(id)?.invoke(null, "Disconnected")
    }

    fun connect() {
        if (instance !== this) return
        handler.removeCallbacks(pingTask)
        val gen = ++generation
        connected = false
        ws?.cancel()
        ws = null
        failRequests()
        CommandExecutor.denyPending()
        handler.removeCallbacks(reconnectTask)
        val token = SecureStore.token()
        val relay = Prefs.relayUrl
        if (token == null || relay.isEmpty()) {
            ModeManager.set(Mode.OFF, "pairing unavailable")
            lastError = "Cannot load pairing. Check device unlock or forget the pairing in Settings."
            changed()
            return
        }
        changed()
        val url = relay.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/phone/ws"
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        ws = client.newWebSocket(req, Listener(gen))
    }

    private inner class Listener(val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            handler.post {
                if (gen != generation || ws !== webSocket) return@post
                connected = true
                lastError = null
                backoffSeconds = 1
                lastRx = android.os.SystemClock.elapsedRealtime()
                sendState()
                Notifications.refresh(this@RelayService); changed()
                handler.removeCallbacks(pingTask)
                handler.postDelayed(pingTask, 5_000L)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            lastRx = android.os.SystemClock.elapsedRealtime()
            val msg = try { JSONObject(text) } catch (e: Exception) { return }
            handler.post { if (gen == generation && ws === webSocket) handle(msg) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            if (gen == generation) handler.post { if (gen == generation) dropped(code, reason) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (gen == generation) handler.post { if (gen == generation) dropped(response?.code ?: 0, t.message) }
        }
    }

    private fun dropped(code: Int, reason: String?) {
        if (!connected && ws == null) return
        connected = false
        ws = null
        generation++
        handler.removeCallbacks(pingTask)
        CommandExecutor.denyPending()
        failRequests()
        if (code == 401 || code == 403) {
            // HTTP rejections can also come from a proxy. Preserve the local
            // pairing until the owner retries or explicitly forgets it.
            ModeManager.set(Mode.OFF, "relay denied connection")
            lastError = "Relay refused the connection. Check the relay or unpair in Settings."
        } else if (code == 4401) {
            // The relay no longer knows this phone (unpaired or paired again from another phone).
            lastError = "This phone is no longer paired. Pair it again."
            SecureStore.clear()
            Prefs.clearLink()
            ModeManager.set(Mode.OFF, "unpaired")
            stopSelf()
        } else {
            lastError = if (reason.isNullOrBlank()) "Disconnected" else reason
            val delay = backoffSeconds * 1000L + Random.nextLong(0, 500)
            backoffSeconds = (backoffSeconds * 2).coerceAtMost(60)
            handler.postDelayed(reconnectTask, delay)
        }
        Notifications.refresh(this)
        changed()
    }

    private fun handle(msg: JSONObject) {
        when (msg.optString("type")) {
            "welcome" -> {
                serverOffsetMs = msg.optLong("server_time", System.currentTimeMillis()) - System.currentTimeMillis()
                msg.optString("mcp_url").takeIf { it.isNotEmpty() }?.let { Prefs.mcpUrl = it }
            }
            "cmd" -> CommandExecutor.submit(msg)
            "cancel" -> CommandExecutor.cancel(msg.optString("id"))
            "approve_ai" -> askAiApproval(msg)
            "rpc_result" -> {
                val cb = rpcs.remove(msg.optString("rid")) ?: return
                val ok = msg.optBoolean("ok")
                if (ok) cb(msg.optJSONObject("data") ?: JSONObject(), null)
                else cb(null, msg.optJSONObject("error")?.optString("message") ?: "Failed")
            }
        }
    }

    private fun askAiApproval(msg: JSONObject) {
        val reqId = msg.optString("req_id")
        val name = msg.optString("name").ifBlank { "An AI app" }.take(60)
        val host = msg.optString("client_host").take(80)
        val ttl = msg.optLong("ttl_ms", 60_000L)
        val shown = ApprovalOverlay.showAiSignIn(name, host, ttl) { allow, finalName ->
            answerAiApproval(reqId, allow, finalName)
        }
        if (!shown) Notifications.showAiApproval(this, reqId, name, host)
    }

    fun sendRaw(obj: JSONObject): Boolean = ws?.send(obj.toString()) ?: false

    fun sendState() {
        if (!connected) return
        sendRaw(DeviceInfo.status(this).put("type", "state"))
    }

    companion object {
        @Volatile var instance: RelayService? = null
            private set
        @Volatile var connected = false
            private set
        @Volatile var lastError: String? = null
            private set
        @Volatile var serverOffsetMs = 0L
            private set
        /** "active" while the AI works or might soon; "idle" otherwise (slower link checks). */
        @Volatile var linkState = "active"
            private set

        fun isActive(): Boolean {
            if (!Prefs.batterySaver) return true
            if (AiSession.state != AiSession.State.IDLE) return true
            val last = CommandExecutor.lastCmdAt
            if (last > 0 && android.os.SystemClock.elapsedRealtime() - last < 5 * 60_000L) return true
            val app = App.instance
            return ModeManager.mode == Mode.CONTROL && DeviceInfo.screenOn(app) && !DeviceInfo.isLocked(app)
        }

        /** A command arrived: go active at once (full screen events back before the action runs). */
        fun activity() {
            if (linkState == "active") return
            val latch = java.util.concurrent.CountDownLatch(1)
            main.post {
                try { instance?.pingTask?.run() ?: PhoneAccessibilityService.instance?.setLight(false) } finally { latch.countDown() }
            }
            latch.await(500, TimeUnit.MILLISECONDS)
        }
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        private val main = Handler(Looper.getMainLooper())

        fun start(ctx: Context, reconnect: Boolean = false) {
            ctx.startForegroundService(Intent(ctx, RelayService::class.java).putExtra("reconnect", reconnect))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RelayService::class.java))
        }

        fun send(obj: JSONObject): Boolean = instance?.sendRaw(obj) ?: false

        fun stateChanged() {
            main.post {
                val svc = instance ?: return@post
                // Task started/ended, screen on/off, mode changed: the link may switch active/idle now.
                if ((if (isActive()) "active" else "idle") != linkState) svc.pingTask.run() else svc.sendState()
            }
        }

        /** Ask the relay something (new code, keys, AI list). The callback runs on the main thread. */
        fun rpc(method: String, params: JSONObject = JSONObject(), cb: (JSONObject?, String?) -> Unit) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                main.post { rpc(method, params, cb) }
                return
            }
            val svc = instance
            if (svc == null || !connected) {
                main.post { cb(null, "Not connected to the relay") }
                return
            }
            val rid = UUID.randomUUID().toString()
            svc.rpcs[rid] = cb
            val sent = svc.sendRaw(JSONObject().put("type", "rpc").put("rid", rid).put("method", method).put("params", params))
            if (!sent) {
                svc.rpcs.remove(rid)
                main.post { cb(null, "Not connected to the relay") }
                return
            }
            main.postDelayed({ svc.rpcs.remove(rid)?.invoke(null, "The relay did not answer") }, 15_000L)
        }

        fun answerAiApproval(reqId: String, allow: Boolean, name: String) {
            send(JSONObject().put("type", "approve_ai_result").put("req_id", reqId).put("allow", allow).put("name", name))
            ActivityLog.add(name.ifBlank { null }, "sign-in", if (allow) "Allowed new AI" else "Denied new AI",
                if (allow) ActivityLog.Result.OK else ActivityLog.Result.DENIED)
        }

        private fun changed() {
            main.post { for (l in listeners) l() }
        }

        fun addListener(l: () -> Unit) = listeners.add(l)
        fun removeListener(l: () -> Unit) = listeners.remove(l)
    }
}

