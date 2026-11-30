package app.linkpoint.core

import app.linkpoint.core.render.MeshCostData
import app.linkpoint.core.render.costData
import app.linkpoint.core.scene.LlMesh
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * U-57: `LlMesh.costData` — the mesh header's per-LOD byte sizes as
 * ARC cost data (`LLMeshCostData::init`), read from the header alone
 * with no geometry decode.
 */
class LlMeshCostDataTest {

    /** Minimal binary-LLSD writer for building mesh headers (same shape as MeshAndSceneTest's). */
    private class B {
        val out = ByteArrayOutputStream()
        fun raw(vararg b: Int) = apply { b.forEach { out.write(it) } }
        fun i32(v: Int) = apply { out.write(ByteBuffer.allocate(4).putInt(v).array()) }
        fun key(k: String) = apply { raw('k'.code).i32(k.length); out.write(k.toByteArray()) }
        fun int(v: Int) = apply { raw('i'.code).i32(v) }
        fun map(n: Int) = raw('{'.code).i32(n)
        fun endMap() = raw('}'.code)
        fun bytes() = out.toByteArray()
    }

    private fun header(lods: Map<String, Int>): ByteArray {
        val b = B().map(lods.size)
        for ((lod, size) in lods) {
            b.key(lod).map(2).key("offset").int(0).key("size").int(size).endMap()
        }
        return b.endMap().bytes()
    }

    @Test
    fun costDataFromFullHeader() {
        val asset = header(
            mapOf(
                "lowest_lod" to 16000, "low_lod" to 32000,
                "medium_lod" to 64000, "high_lod" to 128000,
            ),
        )
        val costs = LlMesh.costData(asset)!!
        assertEquals(976f, costs.estTrisByLOD[0])
        assertEquals(1976f, costs.estTrisByLOD[1])
        assertEquals(3976f, costs.estTrisByLOD[2])
        assertEquals(7976f, costs.estTrisByLOD[3])
    }

    @Test
    fun costDataFillsMissingLodsFromHigher() {
        val asset = header(mapOf("lowest_lod" to 16000, "high_lod" to 128000))
        val costs = LlMesh.costData(asset)!!
        assertEquals(976f, costs.estTrisByLOD[0])
        assertEquals(7976f, costs.estTrisByLOD[1])
        assertEquals(7976f, costs.estTrisByLOD[2])
        assertEquals(7976f, costs.estTrisByLOD[3])
    }

    @Test
    fun costDataNullWithoutHighLodOrBadHeader() {
        assertNull(LlMesh.costData(header(mapOf("lowest_lod" to 16000))))
        assertNull(LlMesh.costData(ByteArray(0)))
        assertNull(LlMesh.costData("not a mesh".encodeToByteArray()))
    }

    @Test
    fun costDataMatchesFromLodSizes() {
        val asset = header(
            mapOf(
                "lowest_lod" to 16000, "low_lod" to 32000,
                "medium_lod" to 64000, "high_lod" to 128000,
            ),
        )
        val viaHeader = LlMesh.costData(asset)!!
        val viaSizes = MeshCostData.fromLodSizes(intArrayOf(16000, 32000, 64000, 128000))!!
        assertEquals(viaSizes.estTrisByLOD.toList(), viaHeader.estTrisByLOD.toList())
    }
}
