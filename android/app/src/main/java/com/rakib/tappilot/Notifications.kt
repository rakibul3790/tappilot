package com.rakib.tappilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.rakib.tappilot.ui.MainActivity

object Notifications {
    const val CH_STATUS = "status"
    const val CH_APPROVAL = "approval"
    const val ID_STATUS = 1
    const val ID_AI_APPROVAL = 2

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Status", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_APPROVAL, "Approvals", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun action(ctx: Context, act: String, code: Int, extras: Intent.() -> Unit = {}): PendingIntent {
        val i = Intent(ctx, NotificationActionReceiver::class.java).setAction(act).apply(extras)
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun status(ctx: Context): Notification {
        val mode = ModeManager.mode
        val title = "${Config.APP_NAME} · ${mode.label}"
        val last = ActivityLog.lastAiUse()?.ai
        val text = when {
            !SecureStore.hasToken() -> "Not paired yet"
            !RelayService.connected -> "Offline, trying again…"
            mode == Mode.CONTROL -> (last ?: "Your AI") + " can control this phone"
            mode == Mode.VIEW -> (last ?: "Your AI") + " can see the screen only"
            else -> "Connected · AI can't see or do anything"
        }
        val b = Notification.Builder(ctx, CH_STATUS)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp(ctx))
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (ModeManager.offAt > 0) {
            val mins = ((ModeManager.offAt - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0) + 1
            b.setSubText("Turns off in $mins min")
        }
        if (mode != Mode.OFF) {
            b.addAction(Notification.Action.Builder(null, "Stop", action(ctx, NotificationActionReceiver.STOP, 1)).build())
        }
        if (mode == Mode.CONTROL) {
            b.addAction(Notification.Action.Builder(null, "View only", action(ctx, NotificationActionReceiver.VIEW, 2)).build())
        }
        return b.build()
    }

    fun refresh(ctx: Context) {
        if (RelayService.instance == null) return
        ctx.getSystemService(NotificationManager::class.java)!!.notify(ID_STATUS, status(ctx))
    }

    /** Used when the Accessibility service is off and the on-screen popup can't be shown. */
    fun showAiApproval(ctx: Context, reqId: String, name: String, host: String) {
        val n = Notification.Builder(ctx, CH_APPROVAL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Allow $name to use this phone?")
            .setContentText("Sign-in from $host. Deny if this wasn't you.")
            .setAutoCancel(true)
            .setTimeoutAfter(70_000L)
            .setContentIntent(openApp(ctx))
            .addAction(Notification.Action.Builder(null, "Deny", action(ctx, NotificationActionReceiver.AI_DENY, 3) {
                putExtra("req_id", reqId); putExtra("name", name)
            }).build())
            .addAction(Notification.Action.Builder(null, "Allow", action(ctx, NotificationActionReceiver.AI_ALLOW, 4) {
                putExtra("req_id", reqId); putExtra("name", name)
            }).build())
            .build()
        ctx.getSystemService(NotificationManager::class.java)!!.notify(ID_AI_APPROVAL, n)
    }

    fun clearAiApproval(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)!!.cancel(ID_AI_APPROVAL)
    }
}
