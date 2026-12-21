// JVM-only stand-ins for the timer tests. This directory isn't an Android source set.
package android.os

object SystemClock {
    var elapsed = 1000L
    fun elapsedRealtime() = elapsed
}
object Looper {
    fun getMainLooper() = this
    fun myLooper() = this
}
class Handler(private val looper: Looper) {
    companion object {
        val pending = mutableListOf<Runnable>()
        val timers = mutableListOf<Pair<Long, Runnable>>()
        fun drain() {
            while (pending.isNotEmpty()) pending.removeAt(0).run()
        }
    }
    fun post(task: Runnable) = pending.add(task)
    fun postDelayed(task: Runnable, delay: Long) = timers.add(delay to task)
    fun removeCallbacks(task: Runnable) { timers.removeAll { it.second === task } }
}
