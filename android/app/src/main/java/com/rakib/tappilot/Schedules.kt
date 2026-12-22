package com.rakib.tappilot

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Point 15: run a saved macro at a set time, once or repeating. The phone keeps the schedules and
 * sets an exact alarm for each, so a schedule also runs when the relay can't be reached. Only saved
 * macros can be scheduled: an AI chat can't be woken up from here. Max 20 schedules.
 */
object Schedules {
    const val MAX = 20
    val DAYS = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat") // Calendar.SUNDAY = 1

    class Sched(
        val id: String, val macroId: String, val hour: Int, val minute: Int,
        val days: List<String>, // empty = one time on [date]
        val date: String, var enabled: Boolean, var lastRun: Long = 0, var lastResult: String = "",
    ) {
        fun timeText() = "%02d:%02d".format(hour, minute)
        fun daysText(): String = when {
            days.isEmpty() -> date
            days.size == 7 -> "daily"
            else -> days.joinToString(", ")
        }
        fun toJson(): JSONObject = JSONObject().put("id", id).put("macro_id", macroId).put("h", hour).put("m", minute)
            .put("days", JSONArray(days)).put("date", date).put("on", enabled).put("last_run", lastRun).put("last_result", lastResult)
        fun brief(): JSONObject {
            val mac = Macros.find(macroId)
            return JSONObject().put("id", id).put("macro", mac?.name ?: "(deleted)").put("time", timeText())
                .put("days", daysText()).put("enabled", enabled).put("next_run", next(this) ?: JSONObject.NULL)
                .put("last_run", lastRun).put("last_result", lastResult)
        }
        companion object {
            fun from(o: JSONObject): Sched {
                val d = ArrayList<String>()
                o.optJSONArray("days")?.let { a -> for (i in 0 until a.length()) d.add(a.optString(i)) }
                return Sched(o.optString("id"), o.optString("macro_id"), o.optInt("h"), o.optInt("m"), d,
                    o.optString("date"), o.optBoolean("on", true), o.optLong("last_run"), o.optString("last_result"))
            }
        }
    }

    private val lock = Any()
    private var cache: MutableList<Sched>? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    private fun changed() = listeners.forEach { try { it() } catch (e: Exception) { } }

    private fun file() = File(App.instance.filesDir, "schedules.json")

    private fun load(): MutableList<Sched> {
        cache?.let { return it }
        val out = ArrayList<Sched>()
        try {
            val f = file()
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { out.add(Sched.from(it)) }
            }
        } catch (e: Exception) { }
        cache = out
        return out
    }

    private fun save() {
        val a = JSONArray()
        load().forEach { a.put(it.toJson()) }
        val tmp = File(App.instance.filesDir, "schedules.json.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(file())
    }

    fun all(): List<Sched> = synchronized(lock) { load().toList() }
    fun get(id: String): Sched? = synchronized(lock) { load().firstOrNull { it.id == id } }

    /** Next run time in ms, or null if it will not run again. */
    fun next(s: Sched, from: Long = System.currentTimeMillis()): Long? {
        if (!s.enabled) return null
        val c = Calendar.getInstance()
        if (s.days.isEmpty()) {
            val p = s.date.split("-").mapNotNull { it.toIntOrNull() }
            if (p.size != 3) return null
            c.set(p[0], p[1] - 1, p[2], s.hour, s.minute, 0); c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis.takeIf { it > from }
        }
        c.timeInMillis = from
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        c.set(Calendar.HOUR_OF_DAY, s.hour); c.set(Calendar.MINUTE, s.minute)
        for (i in 0..7) {
            if (i > 0) c.add(Calendar.DAY_OF_YEAR, 1)
            val day = DAYS[c.get(Calendar.DAY_OF_WEEK) - 1]
            if (day in s.days && c.timeInMillis > from) return c.timeInMillis
        }
        return null
    }

    fun parseTime(t: String): Pair<Int, Int> {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(t.trim()) ?: throw CmdError("bad_arguments", "time must be HH:MM (24-hour).")
        val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
        if (h !in 0..23 || mi !in 0..59) throw CmdError("bad_arguments", "time must be HH:MM (24-hour).")
        return h to mi
    }

    fun create(macroId: String, hour: Int, minute: Int, days: List<String>, date: String): Sched {
        val d = days.map { it.lowercase().take(3) }.filter { it in DAYS }.distinct()
        if (d.isEmpty() && !Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(date)) throw CmdError("bad_arguments", "Give days, daily=true, or a date YYYY-MM-DD.")
        val s = Sched(UUID.randomUUID().toString().take(8), macroId, hour, minute, d, if (d.isEmpty()) date else "", true)
        if (d.isEmpty() && next(s) == null) throw CmdError("bad_arguments", "That date and time has already passed.")
        synchronized(lock) {
            val list = load()
            if (list.size >= MAX) throw CmdError("limit", "There are already $MAX schedules. Delete one first.")
            list.add(s); save()
        }
        arm(App.instance, s)
        changed()
        return s
    }

    fun setEnabled(s: Sched, on: Boolean) {
        synchronized(lock) { s.enabled = on; save() }
        if (on) arm(App.instance, s) else disarm(App.instance, s)
        changed()
    }

    fun delete(id: String) {
        val s = get(id) ?: return
        disarm(App.instance, s)
        synchronized(lock) { load().removeAll { it.id == id }; save() }
        changed()
    }

    fun deleteForMacro(macroId: String) {
        all().filter { it.macroId == macroId }.forEach { delete(it.id) }
    }

    private fun pi(ctx: Context, s: Sched): PendingIntent =
        PendingIntent.getBroadcast(ctx, s.id.hashCode(), Intent(ctx, ScheduleReceiver::class.java).setAction("run").putExtra("id", s.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun arm(ctx: Context, s: Sched) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = next(s) ?: run { disarm(ctx, s); return }
        try {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(ctx, s))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(ctx, s))
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(ctx, s))
        }
    }

    private fun disarm(ctx: Context, s: Sched) {
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, s))
    }

    /** After boot, app update or app start. */
    fun armAll(ctx: Context) { all().forEach { arm(ctx, it) } }

    fun finished(s: Sched, result: String) {
        synchronized(lock) {
            s.lastRun = System.currentTimeMillis(); s.lastResult = result.take(80)
            if (s.days.isEmpty()) s.enabled = false
            save()
        }
        arm(App.instance, s)
        changed()
    }

    // ---------- the "Running" notification with Stop ----------
    private const val CH = "schedules"
    private const val NID = 7

    fun showRunning(ctx: Context, name: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(android.app.NotificationChannel(CH, "Schedules", NotificationManager.IMPORTANCE_DEFAULT))
        val stop = PendingIntent.getBroadcast(ctx, 77, Intent(ctx, ScheduleReceiver::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(NID, Notification.Builder(ctx, CH).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Running $name").setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build())
    }

    fun showDone(ctx: Context, name: String, result: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(android.app.NotificationChannel(CH, "Schedules", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(NID, Notification.Builder(ctx, CH).setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("$name: $result").setAutoCancel(true).build())
    }
}

/** Alarm for a schedule fired (or Stop pressed on the Running notification). */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "stop" -> CommandExecutor.stopLocal()
            "run" -> {
                val s = Schedules.get(intent.getStringExtra("id") ?: return) ?: return
                CommandExecutor.runSchedule(s)
            }
        }
    }
}
