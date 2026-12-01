package app.linkpoint.core.diagnostics

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The diagnostics log buffer + facade (bug reporting, Joe's order
 * Dec 1, 2026 — spec: bug-reporting-spec.md in the Android goal's
 * hidden_files). Every shell routes its log lines through [LpLog];
 * the buffer keeps the last [LogBuffer.CAPACITY] lines in memory so a
 * crash report can carry the tail of what the viewer was doing when
 * it died — the Nov 28, 2026 PC login crash left no evidence at all,
 * and the Nov 30 render errors never reached any log.
 *
 * Threading: one atomicfu lock (the core's seam-#8 pattern, same as
 * SynchronizedMap). Crash handlers may call [LogBuffer.add] from any
 * thread, including a dying one — the lock is never held across a
 * suspension or an allocation-heavy copy: [tail] copies under the
 * lock and returns.
 */
class LogBuffer(val capacity: Int = CAPACITY) {
    private val lock = SynchronizedObject()
    private val lines = ArrayDeque<String>()

    fun add(line: String) {
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > capacity) lines.removeFirst()
        }
    }

    /** The last [n] lines, oldest first — the report's log tail. */
    fun tail(n: Int = TAIL_LINES): List<String> = synchronized(lock) {
        if (lines.size <= n) lines.toList() else lines.drop(lines.size - n)
    }

    val size: Int get() = synchronized(lock) { lines.size }

    fun clear() = synchronized(lock) { lines.clear() }

    companion object {
        const val CAPACITY = 300
        const val TAIL_LINES = 200
    }
}

/**
 * The one log facade every format writes through. Shells ALSO mirror
 * each line to their platform log / log file (the buffer is the
 * report's source, not a replacement for the on-disk log).
 */
object LpLog {
    val buffer = LogBuffer()

    fun i(tag: String, message: String) = buffer.add("I/$tag: $message")
    fun w(tag: String, message: String) = buffer.add("W/$tag: $message")
    fun e(tag: String, message: String) = buffer.add("E/$tag: $message")
    fun e(tag: String, message: String, throwable: Throwable) =
        buffer.add("E/$tag: $message\n${throwable.stackTraceToString()}")
}
