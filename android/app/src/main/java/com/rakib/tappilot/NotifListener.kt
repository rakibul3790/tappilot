package com.rakib.tappilot

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Point 11: keeps the last 50 notifications in memory only (never on disk), so an AI can read
 * the ones from apps the user ticked. OTP, banking and private texts are hidden; blocked apps never show.
 */
class NotifListener : NotificationListenerService() {
    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!Prefs.notifOn) return
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras ?: Bundle()
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val e = Entry(sbn.key, sbn.packageName, title.take(200), text.take(1000), sbn.postTime,
            n.visibility == Notification.VISIBILITY_SECRET, sbn)
        synchronized(items) {
            items.removeAll { it.key == e.key }
            items.add(0, e)
            while (items.size > MAX) items.removeAt(items.size - 1)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        synchronized(items) { items.removeAll { it.key == sbn.key } }
    }

    class Entry(val key: String, val pkg: String, val title: String, val text: String, val time: Long,
                val secret: Boolean, val sbn: StatusBarNotification)

    companion object {
        private const val MAX = 50
        @Volatile var instance: NotifListener? = null
            private set
        private val items = ArrayList<Entry>()

        fun hasAccess(): Boolean {
            val app = App.instance
            val flat = Settings.Secure.getString(app.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(app, NotifListener::class.java).flattenToString()
            return flat.split(":").any { it.equals(me, true) }
        }

        fun accessIntent(): Intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun clear() { synchronized(items) { items.clear() } }

        private fun visible(e: Entry): Boolean =
            e.pkg in Prefs.notifApps && !Prefs.isBlocked(e.pkg)

        private fun replyAction(e: Entry): Notification.Action? =
            e.sbn.notification?.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

        private fun check() {
            if (!Prefs.notifOn) throw CmdError("not_enabled", "Notifications for AI is off. Ask the user to turn it on in the app's Settings.")
            if (!hasAccess() || instance == null) throw CmdError("not_enabled", "The phone has not given notification access yet. Ask the user to allow it in the app's Settings.")
        }

        /** read_notifications */
        fun read(sinceMin: Int, app: String?, limit: Int): JSONObject {
            check()
            val since = System.currentTimeMillis() - sinceMin * 60_000L
            val out = JSONArray()
            var hidden = 0
            val snapshot = synchronized(items) { items.toList() }
            for (e in snapshot) {
                if (out.length() >= limit) break
                if (e.time < since || !visible(e)) continue
                if (!app.isNullOrBlank() && e.pkg != app) continue
                val secret = e.secret || Secrets.looksOtp(e.title + " " + e.text) || Secrets.looksCard(e.text) ||
                    Secrets.looksBanking(e.title + " " + e.text)
                if (secret) hidden++
                out.put(JSONObject().put("key", e.key).put("app", DeviceInfo.appLabel(App.instance, e.pkg)).put("package", e.pkg)
                    .put("title", if (secret && e.secret) "[hidden]" else e.title)
                    .put("text", if (secret) "[hidden]" else e.text)
                    .put("time", e.time).put("can_reply", !secret && replyAction(e) != null))
            }
            if (Prefs.notifApps.isEmpty()) {
                return JSONObject().put("notifications", out).put("note", "No apps are ticked in Notifications for AI on the phone.")
            }
            return JSONObject().put("notifications", out).put("count", out.length()).put("hidden", hidden)
        }

        fun find(key: String): Entry {
            check()
            val e = synchronized(items) { items.firstOrNull { it.key == key } }
                ?: throw CmdError("not_found", "No such notification (it may be gone). Read notifications again.")
            if (!visible(e)) throw CmdError("not_found", "No such notification.")
            return e
        }

        fun canReply(e: Entry) = replyAction(e) != null &&
            !(e.secret || Secrets.looksOtp(e.title + " " + e.text) || Secrets.looksBanking(e.title + " " + e.text))

        /** reply_notification (the caller has already asked the user). */
        fun reply(e: Entry, text: String): JSONObject {
            val action = replyAction(e) ?: throw CmdError("cant_reply", "This notification has no reply box.")
            if (!canReply(e)) throw CmdError("cant_reply", "Replying to this notification is not allowed.")
            val inputs = action.remoteInputs ?: throw CmdError("cant_reply", "This notification has no reply box.")
            val intent = Intent()
            val results = Bundle()
            for (ri in inputs) if (ri.allowFreeFormInput) results.putCharSequence(ri.resultKey, text)
            RemoteInput.addResultsToIntent(inputs, intent, results)
            try {
                action.actionIntent.send(App.instance, 0, intent)
            } catch (ex: Exception) {
                throw CmdError("failed", "The app did not take the reply.")
            }
            return JSONObject().put("ok", true)
        }

        /** dismiss_notification */
        fun dismiss(e: Entry): JSONObject {
            val l = instance ?: throw CmdError("not_enabled", "Notification access is not active.")
            l.cancelNotification(e.key)
            synchronized(items) { items.removeAll { it.key == e.key } }
            return JSONObject().put("ok", true)
        }
    }
}
