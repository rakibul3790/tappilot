package com.rakib.tappilot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Point 14: saved tasks run again with one phrase. Kept on this phone (files/macros.json), so they
 * also run from the app and from schedules when the relay is unreachable. Max 50 macros, 50 steps each.
 */
object Macros {
    const val MAX = 50
    const val MAX_STEPS = 50
    val STEP_TOOLS = setOf("tap", "tap_text", "long_press", "swipe", "scroll", "type_text", "press_key", "open_app", "wait_for_text")

    class Macro(
        val id: String, var name: String, var phrases: List<String>, var steps: JSONArray,
        var askBeforeRun: Boolean, val created: Long, var updated: Long,
        var lastRun: Long = 0, var lastResult: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("phrases", JSONArray(phrases))
            .put("steps", steps).put("ask", askBeforeRun).put("created", created).put("updated", updated)
            .put("last_run", lastRun).put("last_result", lastResult)
        fun brief(): JSONObject = JSONObject().put("id", id).put("name", name).put("phrases", JSONArray(phrases))
            .put("steps_count", steps.length()).put("ask_before_run", askBeforeRun)
            .put("last_run", lastRun).put("last_result", lastResult)
        companion object {
            fun from(o: JSONObject): Macro {
                val ph = ArrayList<String>()
                o.optJSONArray("phrases")?.let { a -> for (i in 0 until a.length()) ph.add(a.optString(i)) }
                return Macro(o.optString("id"), o.optString("name"), ph, o.optJSONArray("steps") ?: JSONArray(),
                    o.optBoolean("ask"), o.optLong("created"), o.optLong("updated"), o.optLong("last_run"), o.optString("last_result"))
            }
        }
    }

    private val lock = Any()
    private var cache: MutableList<Macro>? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    private fun changed() = listeners.forEach { try { it() } catch (e: Exception) { } }

    private fun file() = File(App.instance.filesDir, "macros.json")

    private fun load(): MutableList<Macro> {
        cache?.let { return it }
        val out = ArrayList<Macro>()
        try {
            val f = file()
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { out.add(Macro.from(it)) }
            }
        } catch (e: Exception) { }
        cache = out
        return out
    }

    private fun save() {
        val a = JSONArray()
        load().forEach { a.put(it.toJson()) }
        val tmp = File(App.instance.filesDir, "macros.json.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(file())
    }

    fun all(): List<Macro> = synchronized(lock) { load().toList() }

    fun find(nameOrId: String): Macro? {
        val q = nameOrId.trim()
        if (q.isEmpty()) return null
        return synchronized(lock) {
            val list = load()
            list.firstOrNull { it.id == q }
                ?: list.firstOrNull { it.name.equals(q, true) }
                ?: list.firstOrNull { m -> m.phrases.any { it.equals(q, true) } }
                ?: list.firstOrNull { it.name.contains(q, true) || m(it).contains(q.lowercase()) }
        }
    }

    private fun m(x: Macro) = x.phrases.joinToString(" ").lowercase()

    /** Checks steps: allowed tools, size, and no step that opens a blocked app. */
    fun validate(steps: JSONArray) {
        if (steps.length() == 0) throw CmdError("bad_arguments", "A macro needs at least one step.")
        if (steps.length() > MAX_STEPS) throw CmdError("bad_arguments", "At most $MAX_STEPS steps in a macro.")
        val svc = PhoneAccessibilityService.instance
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i) ?: throw CmdError("bad_arguments", "Step $i is not an object.")
            val t = st.optString("tool")
            if (t !in STEP_TOOLS) throw CmdError("bad_arguments", "Step $i: $t can't be used in a macro.")
            if (t == "type_text" && st.optJSONObject("args")?.optString("text").isNullOrEmpty())
                throw CmdError("bad_arguments", "Step $i: type_text needs text.")
            if (t == "open_app" && svc != null) {
                val name = st.optJSONObject("args")?.optString("name").orEmpty()
                val pkg = try { Actions.findApp(svc, name).pkg } catch (e: CmdError) { null }
                if (Prefs.isBlocked(pkg ?: name)) throw CmdError("blocked_app", "Step $i opens a blocked app; macros can't use it.")
            }
        }
    }

    fun save(name: String, phrases: List<String>, steps: JSONArray, ask: Boolean): Macro {
        val n = name.trim().take(60)
        if (n.isEmpty()) throw CmdError("bad_arguments", "The macro needs a name.")
        validate(steps)
        val now = System.currentTimeMillis()
        val m = synchronized(lock) {
            val list = load()
            val old = list.firstOrNull { it.name.equals(n, true) }
            if (old != null) {
                old.phrases = phrases.map { it.trim() }.filter { it.isNotEmpty() }.take(10)
                old.steps = steps; old.askBeforeRun = ask; old.updated = now
                save(); old
            } else {
                if (list.size >= MAX) throw CmdError("limit", "There are already $MAX macros. Delete one first.")
                val x = Macro(UUID.randomUUID().toString().take(8), n, phrases.map { it.trim() }.filter { it.isNotEmpty() }.take(10),
                    steps, ask, now, now)
                list.add(x); save(); x
            }
        }
        changed()
        return m
    }

    fun update(m: Macro, block: (Macro) -> Unit) {
        synchronized(lock) { block(m); m.updated = System.currentTimeMillis(); save() }
        changed()
    }

    fun delete(id: String) {
        synchronized(lock) { load().removeAll { it.id == id }; save() }
        Schedules.deleteForMacro(id)
        changed()
    }

    fun ran(m: Macro, result: String) {
        synchronized(lock) { m.lastRun = System.currentTimeMillis(); m.lastResult = result.take(80); save() }
        changed()
    }

    /**
     * Steps from a history task. Taps on items with text become tap_text, so the macro still works
     * when the layout moves. Typing is kept only while the app still has it in memory.
     */
    fun stepsFromTask(t: TaskHistory.Task): Pair<JSONArray, Int> {
        val out = JSONArray()
        var skipped = 0
        for (s in t.stepList) {
            val r = s.replay
            if (!s.ok || r == null || r.optString("tool") !in STEP_TOOLS) { skipped++; continue }
            if (r.optString("tool") == "type_text" && r.optJSONObject("args")?.optString("text").isNullOrEmpty()) { skipped++; continue }
            if (out.length() >= MAX_STEPS) { skipped++; continue }
            out.put(JSONObject(r.toString()))
        }
        return out to skipped
    }
}
