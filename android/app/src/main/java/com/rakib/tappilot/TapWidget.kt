package com.rakib.tappilot

import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.rakib.tappilot.ui.MainActivity

/**
 * Home screen widget: Off / View / Control (current one lit) and the last AI task.
 * Taller widget also shows today's task count. Same rules as the Quick Settings tile:
 * View or Control only while the phone is unlocked and the app is set up.
 * No screen content on the widget, only the AI name and the task's short title.
 */
class TapWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) draw(ctx, mgr, id)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle?) {
        draw(ctx, mgr, id)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION_MODE) {
            val want = Mode.values().firstOrNull { it.wire == intent.getStringExtra(EXTRA_MODE) } ?: return
            choose(ctx, want)
            return
        }
        super.onReceive(ctx, intent)
    }

    private fun choose(ctx: Context, want: Mode) {
        if (want == Mode.OFF) { ModeManager.set(Mode.OFF, "widget"); return }
        if (!SecureStore.hasToken() || !A11yHealth.enabledInSettings(ctx)) {
            toast(ctx, "Open ${Config.APP_NAME} to finish setup first")
            openApp(ctx)
            return
        }
        val km = ctx.getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            toast(ctx, "Unlock your phone first, then tap ${want.wireLabel()} again")
            return
        }
        RelayService.start(ctx)
        ModeManager.set(want, "widget")
    }

    private fun Mode.wireLabel() = if (this == Mode.VIEW) "View" else "Control"

    private fun toast(ctx: Context, s: String) = Toast.makeText(ctx.applicationContext, s, Toast.LENGTH_SHORT).show()

    private fun openApp(ctx: Context) {
        try {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    }

    companion object {
        const val ACTION_MODE = "com.rakib.tappilot.WIDGET_MODE"
        const val EXTRA_MODE = "mode"

        /** Redraw every widget (mode changed, task ended). Any thread. */
        fun refresh(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, TapWidget::class.java))
                for (id in ids) draw(ctx, mgr, id)
            } catch (e: Exception) { }
        }

        private fun pending(ctx: Context, m: Mode): PendingIntent {
            val i = Intent(ctx, TapWidget::class.java).setAction(ACTION_MODE).putExtra(EXTRA_MODE, m.wire)
            return PendingIntent.getBroadcast(ctx, m.ordinal + 10, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        fun draw(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_tappilot)
            val mode = ModeManager.mode
            val buttons = listOf(
                Triple(R.id.w_off, Mode.OFF, R.drawable.w_btn_off),
                Triple(R.id.w_view, Mode.VIEW, R.drawable.w_btn_view),
                Triple(R.id.w_control, Mode.CONTROL, R.drawable.w_btn_control),
            )
            for ((vid, m, on) in buttons) {
                val sel = m == mode
                v.setInt(vid, "setBackgroundResource", if (sel) on else R.drawable.w_btn)
                v.setTextColor(vid, if (sel) 0xFF111113.toInt() else 0xFFFFFFFF.toInt())
                v.setOnClickPendingIntent(vid, pending(ctx, m))
            }
            val last = TaskHistory.last()
            v.setTextViewText(R.id.w_last, if (last == null) "No AI tasks yet" else {
                val title = TaskHistory.titleOf(last)
                val time = if (last.running) "working now" else TaskHistory.ago(last.end)
                "Last: $title · ${last.ai} · $time"
            })
            val open = PendingIntent.getActivity(ctx, 1, Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.w_last, open)
            // Taller widget (about 4x2): today's numbers too.
            val h = mgr.getAppWidgetOptions(id)?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0
            if (h >= 110) {
                val today = TaskHistory.today()
                val n = today.size
                val steps = today.sumOf { it.steps }
                v.setTextViewText(R.id.w_count, "Today: $n ${if (n == 1) "task" else "tasks"} · $steps ${if (steps == 1) "step" else "steps"}")
                v.setViewVisibility(R.id.w_count, View.VISIBLE)
            } else v.setViewVisibility(R.id.w_count, View.GONE)
            mgr.updateAppWidget(id, v)
        }
    }
}
