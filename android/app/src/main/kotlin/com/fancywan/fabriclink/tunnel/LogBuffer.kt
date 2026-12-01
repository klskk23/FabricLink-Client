package com.fancywan.fabriclink.tunnel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The recent connection log, numbered so the app can page through it and follow new lines. */
class LogBuffer(private val max: Int = 2000, private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry(val seq: Long, val time: Long, val line: String)

    private val entries = ArrayDeque<Entry>()
    private val _lastSeq = MutableStateFlow(0L)

    /** Sequence number of the newest line (0 when empty); changes after every [add]. */
    val lastSeq: StateFlow<Long> = _lastSeq.asStateFlow()

    /** Optional mirror of every line (e.g. logcat in debug builds). */
    @Volatile var sink: ((Entry) -> Unit)? = null

    fun add(line: String) {
        val e: Entry
        synchronized(entries) {
            e = Entry(_lastSeq.value + 1, clock(), line)
            entries.addLast(e)
            while (entries.size > max) entries.removeFirst()
            _lastSeq.value = e.seq
        }
        sink?.invoke(e)
    }

    /** Up to [limit] entries with seq > [after], oldest first (0 = no limit). */
    fun after(after: Long, limit: Int = 0): List<Entry> = synchronized(entries) {
        val s = entries.filter { it.seq > after }
        if (limit > 0) s.take(limit) else s
    }

    /** The last [n] entries. */
    fun tail(n: Int): List<Entry> = synchronized(entries) { entries.takeLast(n) }
}
