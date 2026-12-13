package app.linkpoint.core.scene

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeshNormalsTest {
    private fun assertNear(expected: Float, actual: Float, eps: Float = 1e-6f) {
        assertTrue(abs(expected - actual) <= eps, "expected $expected, got $actual")
    }

    @Test fun singleTriangleProducesUnitNormals() {
        val positions = floatArrayOf(
            0f, 0f, 0f,
            2f, 0f, 0f,
            0f, 3f, 0f,
        )
        val indices = intArrayOf(0, 1, 2)

        val normals = computeMeshNormals(positions, indices)

        assertEquals(9, normals.size)
        for (v in 0 until 3) {
            assertNear(0f, normals[v * 3])
            assertNear(0f, normals[v * 3 + 1])
            assertNear(1f, normals[v * 3 + 2])
        }
    }

    @Test fun sharedVerticesAreAreaWeightedAndNormalized() {
        // Two triangles sharing vertices 0 and 1 along the X axis:
        // Triangle 1 in XY plane: cross product = (0, 0, 2) (area 1)
        // Triangle 2 in XZ plane: cross product = (0, -6, 0) (area 3)
        // Shared vertices (0, 1) get normalized (0, -6, 2) = (0, -3/sqrt(10), 1/sqrt(10)).
        val positions = floatArrayOf(
            0f, 0f, 0f, // 0 (shared)
            2f, 0f, 0f, // 1 (shared)
            0f, 1f, 0f, // 2 (tri 1 only)
            0f, 0f, 3f, // 3 (tri 2 only)
        )
        val indices = intArrayOf(
            0, 1, 2,
            0, 1, 3,
        )

        val normals = computeMeshNormals(positions, indices)

        val expectedLen = sqrt(6f * 6f + 2f * 2f)
        for (v in listOf(0, 1)) {
            assertNear(0f, normals[v * 3])
            assertNear(-6f / expectedLen, normals[v * 3 + 1])
            assertNear(2f / expectedLen, normals[v * 3 + 2])
        }
        // Vertex 2 belongs only to triangle 1 -> (0, 0, 1).
        assertNear(0f, normals[6])
        assertNear(0f, normals[7])
        assertNear(1f, normals[8])
        // Vertex 3 belongs only to triangle 2 -> (0, -1, 0).
        assertNear(0f, normals[9])
        assertNear(-1f, normals[10])
        assertNear(0f, normals[11])
    }

    @Test fun trailingIncompleteIndicesAreIgnored() {
        val positions = floatArrayOf(
            0f, 0f, 0f,
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f, // unreferenced by any complete triangle
        )
        val indices = intArrayOf(0, 1, 2, 0, 3)

        val normals = computeMeshNormals(positions, indices)

        assertEquals(12, normals.size)
        for (v in 0 until 3) {
            assertNear(0f, normals[v * 3])
            assertNear(0f, normals[v * 3 + 1])
            assertNear(1f, normals[v * 3 + 2])
        }
        // Vertex 3 had no complete triangle -> fallback (0, 0, 1).
        assertNear(0f, normals[9])
        assertNear(0f, normals[10])
        assertNear(1f, normals[11])
    }

    @Test fun zeroVectorFallbackOutputsUnitZInBothModes() {
        // Degenerate collinear triangle + an unreferenced vertex.
        val positions = floatArrayOf(
            0f, 0f, 0f,
            1f, 0f, 0f,
            2f, 0f, 0f,
            5f, 5f, 5f,
        )
        val indices = intArrayOf(0, 1, 2)

        for (resetXY in listOf(true, false)) {
            val normals = computeMeshNormals(positions, indices, resetXYOnFallback = resetXY)
            for (v in 0 until 4) {
                assertEquals(0f, normals[v * 3])
                assertEquals(0f, normals[v * 3 + 1])
                assertEquals(1f, normals[v * 3 + 2])
            }
        }
    }

    @Test fun nearZeroFallbackRespectsResetXYOnFallback() {
        // Cross product u x v = (0, 1e-6, 0) x (0, 0, 1e-7) = (1e-13, 0, 0), length = 1e-13 <= 1e-12f.
        val positions = floatArrayOf(
            0f, 0f, 0f,
            0f, 1e-6f, 0f,
            0f, 0f, 1e-7f,
        )
        val indices = intArrayOf(0, 1, 2)

        val resetNormals = computeMeshNormals(positions, indices, resetXYOnFallback = true)
        for (v in 0 until 3) {
            assertEquals(0f, resetNormals[v * 3])
            assertEquals(0f, resetNormals[v * 3 + 1])
            assertEquals(1f, resetNormals[v * 3 + 2])
        }

        val preservedNormals = computeMeshNormals(positions, indices, resetXYOnFallback = false)
        for (v in 0 until 3) {
            assertTrue(preservedNormals[v * 3] > 0f, "expected non-zero X to be preserved")
            assertEquals(0f, preservedNormals[v * 3 + 1])
            assertEquals(1f, preservedNormals[v * 3 + 2])
        }
    }

    @Test fun nanFallbackRespectsResetXYOnFallback() {
        val positions = floatArrayOf(
            Float.NaN, Float.NaN, Float.NaN,
            1f, 0f, 0f,
            0f, 1f, 0f,
        )
        val indices = intArrayOf(0, 1, 2)

        val resetNormals = computeMeshNormals(positions, indices, resetXYOnFallback = true)
        for (v in 0 until 3) {
            assertEquals(0f, resetNormals[v * 3])
            assertEquals(0f, resetNormals[v * 3 + 1])
            assertEquals(1f, resetNormals[v * 3 + 2])
        }

        val preservedNormals = computeMeshNormals(positions, indices, resetXYOnFallback = false)
        for (v in 0 until 3) {
            assertTrue(preservedNormals[v * 3].isNaN())
            assertTrue(preservedNormals[v * 3 + 1].isNaN())
            assertEquals(1f, preservedNormals[v * 3 + 2])
        }
    }
}
