package app.linkpoint.core.io

import app.linkpoint.core.terrain.TerrainComposition
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Seam #9 §6 V6 (floor table) + V8 (roundToInt ties / TerrainComposition). */
class IntMathTest {

    @Test fun floorDivModMatchTheJdkTable() {
        // (a, b) -> (floorDiv, floorMod): design §6 V6.
        val cases = listOf(
            Triple(-7, 2, -4 to 1),
            Triple(7, 2, 3 to 1),
            Triple(-7, -2, 3 to -1),
            Triple(7, -2, -4 to -1),
            Triple(0, 5, 0 to 0),
            Triple(-1, 2, -1 to 1),
            Triple(6, 3, 2 to 0),
            Triple(-6, 3, -2 to 0),
        )
        for ((a, b, expected) in cases) {
            assertEquals(expected.first, floorDiv(a, b), "floorDiv($a, $b)")
            assertEquals(expected.second, floorMod(a, b), "floorMod($a, $b)")
            assertEquals(a, floorDiv(a, b) * b + floorMod(a, b), "div/mod identity for ($a, $b)")
        }
    }

    @Test fun roundToIntTiesRoundUp() {
        assertEquals(3, 2.5f.roundToInt())
        assertEquals(4, 3.5f.roundToInt())
        assertEquals(1, 0.5f.roundToInt())
        assertEquals(0, 0.49f.roundToInt())
    }

    @Test fun terrainToBytesQuantisesLikeMathRound() {
        // 1.5 / 3 * 255 = 127.5 -> 128 (the tie rounds up, as Math.round did).
        assertContentEquals(
            byteArrayOf(0, -128, -1),
            TerrainComposition.toBytes(floatArrayOf(0f, 1.5f, 3f)),
        )
    }
}
