package com.rakib.tappilot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Small list of AI tasks kept on this phone only (files/tasks.json): who, a short title,
 * start, end, number of steps and how it ended. Feeds the Home numbers and the widget.
 * No typed text is kept. Each step keeps what the AI did, where it touched, and (if the user
 * allows) a small picture of the screen after the step, in files/history (never uploaded, never
 * readable by any AI tool, excluded from backup). Kept 1/7/30 days (Settings), max 500 tasks, 300 MB.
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
        val stepList = ArrayList<Step>()
        val running get() = end == 0L
        fun durationMs(now: Long = System.currentTimeMillis()) = ((if (end == 0L) now else end) - start).coerceAtLeast(0)
        fun toJson(): JSONObject = JSONObject().put("start", start).put("ai", ai).put("title", title)
            .put("end", end).put("steps", steps).put("how", how)
            .put("s", JSONArray().apply { stepList.forEach { put(it.toJson()) } })
    }

    /** One step. [img]: "" no picture, "hidden" (blocked app, password field or protected screen), "y" saved. */
    class Step(
        val idx: Int, val at: Long, val tool: String, val text: String,
        val x: Int, val y: Int, val ok: Boolean, val tookMs: Long, var img: String,
        val fixed: String = "",
        /** Point 14: how to do this step again ({tool, args}) for "Save as macro". Typed text stays in memory only. */
        val replay: JSONObject? = null,
    ) {
        fun toJson(): JSONObject = JSONObject().put("i", idx).put("at", at).put("tool", tool).put("text", text)
            .put("x", x).put("y", y).put("ok", ok).put("ms", tookMs).put("img", img).put("fix", fixed)
            .apply { replay?.let { r -> if (r.optString("tool") != "type_text") put("r", r) } }
        companion object {
            fun from(o: JSONObject) = Step(o.optInt("i"), o.optLong("at"), o.optString("tool"), o.optString("text"),
                o.optInt("x", -1), o.optInt("y", -1), o.optBoolean("ok", true), o.optLong("ms"), o.optString("img"), o.optString("fix"),
                o.optJSONObject("r"))
        }
    }

    private fun dir() = File(App.instance.filesDir, "history")
    fun imageFile(t: Task, s: Step) = File(File(dir(), t.start.toString()), "${s.idx}.webp")

    private const val FILE = "tasks.json"
    private const val MAX_BYTES = 300L * 1024 * 1024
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
                    o.optJSONArray("s")?.let { a -> for (j in 0 until a.length()) a.optJSONObject(j)?.let { t.stepList.add(Step.from(it)) } }
                    out.add(t)
                }
            }
        } catch (e: Exception) { }
        tasks = out
        return out
    }

    private fun save() {
        val cut = System.currentTimeMillis() - Prefs.keepDays * 86_400_000L
        val l = list()
        l.removeAll { it.start < cut }
        while (l.size > MAX) l.removeAt(0)
        pruneImages(l)
        val arr = JSONArray()
        l.forEach { arr.put(it.toJson()) }
        try {
            val tmp = File(App.instance.filesDir, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(file())
        } catch (e: Exception) { }
    }

    /** Delete picture folders of tasks that are gone, then the oldest until under 300 MB. */
    private fun pruneImages(l: MutableList<Task>) {
        try {
            val keep = l.map { it.start.toString() }.toSet()
            val folders = dir().listFiles()?.filter { it.isDirectory } ?: return
            folders.filter { it.name !in keep }.forEach { it.deleteRecursively() }
            var total = folders.filter { it.exists() }.sumOf { f -> f.listFiles()?.sumOf { it.length() } ?: 0L }
            if (total <= MAX_BYTES) return
            for (f in folders.filter { it.exists() }.sortedBy { it.name.toLongOrNull() ?: 0L }) {
                if (total <= MAX_BYTES) break
                if (f.name == current?.start?.toString()) continue
                total -= f.listFiles()?.sumOf { it.length() } ?: 0L
                f.deleteRecursively()
                l.firstOrNull { it.start.toString() == f.name }?.stepList?.forEach { if (it.img == "y") it.img = "" }
            }
        } catch (e: Exception) { }
    }

    /** Record what a step did (after it ran). Returns the step, so a picture can be added. */
    fun addStep(tool: String, text: String, x: Int, y: Int, ok: Boolean, tookMs: Long, fixed: String = "",
                replay: JSONObject? = null): Pair<Task, Step>? {
        val out = synchronized(lock) {
            val t = current ?: return null
            if (!t.running) return null
            val st = Step(t.stepList.size, System.currentTimeMillis(), tool, text.replace(Regex("\\s+"), " ").trim().take(90),
                x, y, ok, tookMs, "", fixed, replay)
            t.stepList.add(st)
            t to st
        }
        changed()
        return out
    }

    /** Picture for a step was saved (or marked hidden). */
    fun imageDone(s: Step, img: String) {
        synchronized(lock) { s.img = img }
        changed()
    }

    /** Apply the Keep history setting now. */
    fun prune() {
        synchronized(lock) { save() }
        changed()
    }

    fun clearImages() {
        synchronized(lock) {
            try { dir().deleteRecursively() } catch (e: Exception) { }
            list().forEach { t -> t.stepList.forEach { it.img = "" } }
            save()
        }
        changed()
    }

    /** Space used by step pictures, in bytes. */
    fun imageBytes(): Long = try { dir().walkTopDown().filter { it.isFile }.sumOf { it.length() } } catch (e: Exception) { 0L }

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
            try { dir().listFiles()?.filter { it.name != run?.start?.toString() }?.forEach { it.deleteRecursively() } } catch (e: Exception) { }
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
