package dev.mirutime.core.local

import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

const val MEMORY_CACHE_IDLE_MS = 60L * 60 * 1000

/**
 * RAM-only LRU cache. An entry is dropped once nothing has read or written it
 * for [idleMs], and the least recently used entries go first above [maxBytes].
 */
class MemoryCache<V : Any>(
    private val maxBytes: Long,
    private val sizeOf: (V) -> Long,
    private val idleMs: Long = MEMORY_CACHE_IDLE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry<V>(val value: V, val size: Long, var usedAt: Long)

    // Access-ordered: iteration starts at the least recently used entry.
    private val entries = LinkedHashMap<String, Entry<V>>(16, 0.75f, true)
    private var total = 0L

    init {
        val ref = WeakReference(this)
        lateinit var task: java.util.concurrent.ScheduledFuture<*>
        task = sweeper.scheduleWithFixedDelay(
            { ref.get()?.evictIdle() ?: run { task.cancel(false) } },
            SWEEP_MINUTES, SWEEP_MINUTES, TimeUnit.MINUTES,
        )
    }

    @Synchronized
    fun get(key: String): V? {
        evictIdle()
        val entry = entries[key] ?: return null
        entry.usedAt = clock()
        return entry.value
    }

    @Synchronized
    fun put(key: String, value: V) {
        remove(key)
        val size = sizeOf(value)
        if (size > maxBytes) return
        entries[key] = Entry(value, size, clock())
        total += size
        val oldest = entries.values.iterator()
        while (total > maxBytes && oldest.hasNext()) {
            total -= oldest.next().size
            oldest.remove()
        }
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)?.let { total -= it.size }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        total = 0
    }

    @Synchronized
    fun evictIdle() {
        val now = clock()
        val all = entries.values.iterator()
        while (all.hasNext()) {
            val entry = all.next()
            if (now - entry.usedAt >= idleMs) {
                total -= entry.size
                all.remove()
            }
        }
    }

    private companion object {
        const val SWEEP_MINUTES = 5L
        val sweeper = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "memory-cache-sweeper").apply { isDaemon = true }
        }
    }
}
