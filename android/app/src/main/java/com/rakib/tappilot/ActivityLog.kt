package com.rakib.tappilot

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** What the AIs did, kept on this phone only (in memory, last 300 entries). */
object ActivityLog {
    enum class Result { OK, DENIED, BLOCKED, FAILED, INFO }

    data class Entry(val time: Long, val ai: String?, val tool: String, val detail: String, val result: Result)

    private val entries = ArrayDeque<Entry>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    @Synchronized
    fun add(ai: String?, tool: String, detail: String, result: Result) {
        entries.addFirst(Entry(System.currentTimeMillis(), ai, tool, detail.take(160), result))
        while (entries.size > 300) entries.removeLast()
        main.post { for (l in listeners) l() }
    }

    @Synchronized
    fun all(): List<Entry> = entries.toList()

    fun lastAiUse(): Entry? = all().firstOrNull { it.ai != null }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
}
