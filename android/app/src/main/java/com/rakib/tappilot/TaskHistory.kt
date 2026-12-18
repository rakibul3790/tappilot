package com.rakib.tappilot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Small list of AI tasks kept on this phone only (files/tasks.json): who, a short title,
 * start, end, number of steps and how it ended. Feeds the Home numbers and the widget.
 * No screen content and no typed text is kept. Last 30 days, at most 500 tasks.
 * (Step pictures and replay come later with the full history.)
 */
object TaskHistory {
    class Task(
        val start: Long,
        val ai: String,
        var title: String,
        var end: Long,
        var steps: Int,
        var how: String,
    ) {
        val running get() = end == 0L
        fun durationMs(now: Long = System.currentTimeMillis()) = ((if (end == 0L) now else end) - start).coerceAtLeast(0)
        fun toJson(): JSONObject = JSONObject().put("start", start).put("ai", ai).put("title", title)
            .put("end", end).put("steps", steps).put("how", how)
    }

    private const val FILE = "tasks.json"
    private const val KEEP_DAYS = 30
    private const val MAX = 500
    private val lock = Any()
    private var tasks: MutableList<Task>? = null
    private var current: Task? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun file() = File(App.instance.filesDir, FILE)

    private fun list(): MutableList<Task> {
        tasks?.let { return it }
        val out = ArrayList<Task>()
        try {
            val f = file()
            if (f.exists()) {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = Task(o.optLong("start"), o.optString("ai", "AI"), o.optString("title"),
                        o.optLong("end"), o.optInt("steps"), o.optString("how"))
                    // A task the app never saw end (app was closed): count it as ended where we lost it.
                    if (t.end == 0L) { t.end = t.start; t.how = "lost" }
                    out.add(t)
                }
            }
        } catch (e: Exception) { }
        tasks = out
        return out
    }

    private fun save() {
        val cut = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val l = list()
        l.removeAll { it.start < cut }
        while (l.size > MAX) l.removeAt(0)
        val arr = JSONArray()
        l.forEach { arr.put(it.toJson()) }
        try {
            val tmp = File(App.instance.filesDir, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(file())
        } catch (e: Exception) { }
    }

    private fun changed() {
        for (l in listeners) try { l() } catch (e: Exception) { }
        TapWidget.refresh(App.instance)
    }

    /** A Control task started. */
    fun start(ai: String) {
        synchronized(lock) {
            current?.let { if (it.running) { it.end = System.currentTimeMillis(); it.how = "new task" } }
            val t = Task(System.currentTimeMillis(), ai, "", 0, 0, "")
            list().add(t)
            current = t
            save()
        }
        changed()
    }

    /** One AI step in the running task. [intent] (if any) becomes the title when none is set yet. */
    fun step(intent: String) {
        synchronized(lock) {
            val t = current ?: return
            if (!t.running) return
            t.steps++
            if (t.title.isEmpty()) intent.replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }?.let { t.title = it.take(60) }
        }
    }

    /** The task ended. [summary] from finish_task becomes the title. */
    fun end(how: String, summary: String = "") {
        synchronized(lock) {
            val t = current ?: return
            if (!t.running) return
            t.end = System.currentTimeMillis()
            t.how = how
            if (summary.isNotBlank()) t.title = summary.replace(Regex("\\s+"), " ").trim().take(60)
            current = null
            save()
        }
        changed()
    }

    fun clear() {
        synchronized(lock) {
            val run = current?.takeIf { it.running }
            list().clear()
            run?.let { list().add(it) }
            save()
        }
        changed()
    }

    fun all(): List<Task> = synchronized(lock) { list().toList() }

    fun dayStart(daysAgo: Int = 0): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, -daysAgo)
    }.timeInMillis

    fun today(): List<Task> { val s = dayStart(); return all().filter { it.start >= s } }

    /** Task counts for the last 7 days, oldest first (index 6 = today). */
    fun last7(): IntArray {
        val all = all()
        return IntArray(7) { i ->
            val from = dayStart(6 - i); val to = if (i == 6) Long.MAX_VALUE else dayStart(5 - i)
            all.count { it.start in from until to }
        }
    }

    fun recent(n: Int): List<Task> = all().sortedByDescending { it.start }.take(n)

    fun last(): Task? = all().maxByOrNull { it.start }

    /** Title for lists: the task's own title, or a plain fallback. */
    fun titleOf(t: Task): String = t.title.ifBlank { if (t.steps == 1) "1 step" else "${t.steps} steps" }

    fun ago(time: Long, now: Long = System.currentTimeMillis()): String {
        val mins = (now - time) / 60_000
        return when {
            mins < 1 -> "just now"
            mins < 60 -> "$mins min ago"
            mins < 24 * 60 -> "${mins / 60} h ago"
            else -> "${mins / (24 * 60)} d ago"
        }
    }

    fun duration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }
}
