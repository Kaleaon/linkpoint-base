package app.linkpoint.core.scene

import kotlin.math.sqrt

/**
 * Geometry for one face of a prim, in the prim's unit space (multiply by the object scale to place it).
 *
 * Extracted from `PrimVolume.kt` by seam #6: `LlMesh` (commonMain)
 * returns faces of this type, while `PrimVolume` itself stays in
 * jvmMain behind `PrimParams` (Objects.kt, seam #1's web). The class
 * has no dependency beyond its arrays, so it moves alone — the
 * InventoryFolder-with-Login precedent.
 */
class MeshFace(
    val faceIndex: Int, val positions: FloatArray, val normals: FloatArray, val uvs: FloatArray, val indices: IntArray,
    /** Rigged meshes only: four joint indices per vertex (into [MeshSkin.jointNames]); unused slots are 0 with weight 0. */
    val skinJoints: IntArray? = null,
    /** Rigged meshes only: four weights per vertex, normalised to sum to 1 (all zero for a vertex with no influence). */
    val skinWeights: FloatArray? = null,
) {
    val vertexCount: Int get() = positions.size / 3
    val isRigged: Boolean get() = skinJoints != null && skinWeights != null
}

internal fun computeMeshNormals(
    positions: FloatArray,
    indices: IntArray,
    resetXYOnFallback: Boolean = true,
): FloatArray {
    val n = FloatArray(positions.size)
    var i = 0
    while (i + 2 < indices.size) {
        val a = indices[i] * 3
        val b = indices[i + 1] * 3
        val c = indices[i + 2] * 3
        val ux = positions[b] - positions[a]
        val uy = positions[b + 1] - positions[a + 1]
        val uz = positions[b + 2] - positions[a + 2]
        val vx = positions[c] - positions[a]
        val vy = positions[c + 1] - positions[a + 1]
        val vz = positions[c + 2] - positions[a + 2]
        val nx = uy * vz - uz * vy
        val ny = uz * vx - ux * vz
        val nz = ux * vy - uy * vx
        n[a] += nx; n[a + 1] += ny; n[a + 2] += nz
        n[b] += nx; n[b + 1] += ny; n[b + 2] += nz
        n[c] += nx; n[c + 1] += ny; n[c + 2] += nz
        i += 3
    }
    var k = 0
    while (k + 2 < n.size) {
        val l = sqrt(n[k] * n[k] + n[k + 1] * n[k + 1] + n[k + 2] * n[k + 2])
        if (l > 1e-12f) {
            n[k] /= l
            n[k + 1] /= l
            n[k + 2] /= l
        } else {
            if (resetXYOnFallback) {
                n[k] = 0f
                n[k + 1] = 0f
            }
            n[k + 2] = 1f
        }
        k += 3
    }
    return n
}
