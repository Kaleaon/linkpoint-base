package app.linkpoint.core.concurrent

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The common replacement for `java.util.concurrent.ConcurrentHashMap`
 * (seam #8, docs/CONCURRENCY-SEAM-DESIGN.md §2B): one small class, one
 * lock, exactly the operations the core's call sites use — nothing
 * more. No library provides a common concurrent map, so this is
 * hand-rolled over a plain [HashMap] guarded by an atomicfu
 * [SynchronizedObject].
 *
 * Recorded divergences from ConcurrentHashMap (design §4):
 * - D1 — iteration is snapshot-based, not weakly-consistent live: the
 *   `*Snapshot()` functions copy under the lock, and a snapshot never
 *   sees later mutations. No call site relies on mid-iteration
 *   visibility.
 * - D2 — one lock per map instead of striping; the maps are small and
 *   every operation is O(1) map work.
 * - D3 — [remove] with a value keeps compare-then-remove semantics.
 * - D4 — [size] is exact at lock acquisition, not approximate.
 */
class SynchronizedMap<K, V> {
    private val lock = SynchronizedObject()
    private val map = HashMap<K, V>()

    operator fun get(key: K): V? = synchronized(lock) { map[key] }

    operator fun set(key: K, value: V) = synchronized(lock) { map[key] = value }

    fun remove(key: K): V? = synchronized(lock) { map.remove(key) }

    fun remove(key: K, value: V): Boolean = synchronized(lock) {
        if (map[key] == value) { map.remove(key); true } else false
    }

    fun containsKey(key: K): Boolean = synchronized(lock) { map.containsKey(key) }

    // `HashMap.putIfAbsent` is a Java Map default method and does not
    // exist on Kotlin/Native — the same semantics, spelled out. (The
    // null-value corner differs: a stored null is returned as-is rather
    // than replaced; no call site stores nulls, so it is unobservable.)
    fun putIfAbsent(key: K, value: V): V? = synchronized(lock) {
        val cur = map[key]
        if (cur == null) { map[key] = value; null } else cur
    }

    fun computeIfPresent(key: K, f: (K, V) -> V): V? = synchronized(lock) {
        val cur = map[key] ?: return@synchronized null
        val next = f(key, cur); map[key] = next; next
    }

    fun clear() = synchronized(lock) { map.clear() }

    val size: Int get() = synchronized(lock) { map.size }

    /** Snapshots only — there is no live iterator (see D1). */
    fun keysSnapshot(): List<K> = synchronized(lock) { map.keys.toList() }
    fun valuesSnapshot(): List<V> = synchronized(lock) { map.values.toList() }
    // Detached pairs, not live entries: on Kotlin/Native a HashMap entry
    // is an EntryRef whose key/value access checks the map's modCount, so
    // destructuring an entry after the lock is released throws
    // ConcurrentModificationException under concurrent structural mutation
    // (U-55 native live leg, kexe exit 134 in Circuit.maintenanceLoop).
    // Materializing the key/value pairs under the lock keeps the snapshot
    // detached on every target; Pair destructuring works identically at
    // all call sites, and JVM behaviour is unchanged.
    fun entriesSnapshot(): List<Pair<K, V>> = synchronized(lock) { map.entries.map { it.key to it.value } }
}
