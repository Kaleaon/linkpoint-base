package app.linkpoint.core.concurrent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.atomicfu.AtomicInt
import kotlinx.atomicfu.AtomicRef
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/**
 * Seam #8 contract vectors (docs/CONCURRENCY-SEAM-DESIGN.md §6.1):
 * the common [SynchronizedMap] and the atomicfu explicit classes under
 * real contention. Contention is coroutines on [Dispatchers.Default] —
 * genuinely multi-threaded on the JVM runner, and the same test code
 * runs on every target's runner.
 */
class SynchronizedMapTest {

    @Test
    fun putIfAbsentRaceHasExactlyOneWinner() = runBlocking {
        val map = SynchronizedMap<String, Int>()
        val results = (1..64).map { i ->
            async(Dispatchers.Default) { map.putIfAbsent("key", i) }
        }.awaitAll()
        // Exactly one caller installed its value (returned null); every
        // other caller observed that same winning value.
        assertEquals(1, results.count { it == null })
        val winner = map["key"]
        assertTrue(winner != null)
        assertTrue(results.all { it == null || it == winner })
        assertEquals(1, map.size)
    }

    @Test
    fun computeIfPresentIsAtomic() = runBlocking {
        val map = SynchronizedMap<String, Int>()
        map["n"] = 0
        val workers = 16
        val each = 500
        (1..workers).map {
            async(Dispatchers.Default) {
                repeat(each) { map.computeIfPresent("n") { _, v -> v + 1 } }
            }
        }.awaitAll()
        assertEquals(workers * each, map["n"])
        // Absent key: no-op, returns null, installs nothing.
        assertNull(map.computeIfPresent("absent") { _, v -> v + 1 })
        assertFalse(map.containsKey("absent"))
    }

    @Test
    fun snapshotsAreIsolatedFromLaterMutation() {
        val map = SynchronizedMap<String, Int>()
        map["a"] = 1
        map["b"] = 2
        val keys = map.keysSnapshot()
        val values = map.valuesSnapshot()
        val entries = map.entriesSnapshot()
        map["c"] = 3
        map.remove("a")
        map.clear()
        assertEquals(setOf("a", "b"), keys.toSet())
        assertEquals(setOf(1, 2), values.toSet())
        assertEquals(mapOf("a" to 1, "b" to 2), entries.associate { it.first to it.second })
        assertEquals(0, map.size)
    }

    @Test
    fun removeWithMismatchedValueIsANoOp() {
        val map = SynchronizedMap<String, Int>()
        map["k"] = 42
        assertFalse(map.remove("k", 7))
        assertEquals(42, map["k"])
        assertTrue(map.remove("k", 42))
        assertNull(map["k"])
        assertFalse(map.remove("k", 42))
    }

    @Test
    fun sizeIsExactUnderContention() = runBlocking {
        val map = SynchronizedMap<Int, Int>()
        val workers = 16
        val each = 250
        (0 until workers).map { w ->
            async(Dispatchers.Default) {
                for (i in 0 until each) map[w * each + i] = i
            }
        }.awaitAll()
        assertEquals(workers * each, map.size)
        assertEquals(workers * each, map.keysSnapshot().size)
    }

    @Test
    fun atomicsHoldUnderContention() = runBlocking {
        val count: AtomicInt = atomic(0)
        val slot: AtomicRef<String?> = atomic(null)
        val workers = 16
        val each = 500
        (1..workers).map { w ->
            async(Dispatchers.Default) {
                repeat(each) { count.incrementAndGet() }
                slot.compareAndSet(null, "winner-$w")
            }
        }.awaitAll()
        assertEquals(workers * each, count.value)
        assertTrue(slot.value?.startsWith("winner-") == true)
    }
}
