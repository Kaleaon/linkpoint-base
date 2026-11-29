package app.linkpoint.core.io

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seam #9 §6 V3: the kotlin.random.Random contract Particles relies on —
 * same seed, same sequence; every value in [0, 1). Exact values are NOT
 * asserted (the design records the linux_x64 observations for reference
 * only; target drift must not break this test).
 */
class RandomVectorTest {

    @Test fun sameSeedProducesTheSameSequence() {
        val a = Random(42)
        val b = Random(42)
        repeat(100) { assertEquals(a.nextFloat(), b.nextFloat()) }
    }

    @Test fun valuesStayInUnitRange() {
        val r = Random(1234)
        repeat(10_000) {
            val v = r.nextFloat()
            assertTrue(v >= 0f && v < 1f, "nextFloat out of range: $v")
        }
    }
}
