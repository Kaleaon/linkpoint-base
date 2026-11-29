package app.linkpoint.core.scene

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
