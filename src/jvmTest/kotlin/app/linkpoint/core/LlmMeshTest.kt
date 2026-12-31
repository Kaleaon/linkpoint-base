package app.linkpoint.core

import app.linkpoint.core.scene.LlmMesh
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * AV-7: the .llm decoder against a synthetic stream built to the viewer's
 * layout (LLPolyMeshSharedData::loadData / LLPolyMorphData::loadBinary),
 * including the loader's synthesised physics morph clones.
 */
class LlmMeshTest {
    private class Writer {
        private val out = ByteArrayOutputStream()

        fun u8(v: Int) = out.write(v and 0xFF)

        fun u16(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }

        fun s32(v: Int) {
            for (i in 0 until 4) out.write((v shr (8 * i)) and 0xFF)
        }

        fun u32(v: Int) = s32(v)

        fun f32(v: Float) = s32(v.toBits())

        fun vec3(
            x: Float,
            y: Float,
            z: Float,
        ) {
            f32(x)
            f32(y)
            f32(z)
        }

        fun vec2(
            x: Float,
            y: Float,
        ) {
            f32(x)
            f32(y)
        }

        fun raw(b: ByteArray) = out.write(b)

        fun name64(s: String) {
            val bytes = s.encodeToByteArray()
            out.write(bytes)
            repeat(64 - bytes.size) { out.write(0) }
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun syntheticLlm(): ByteArray {
        val w = Writer()
        w.raw("Linden Binary Mesh 1.0".encodeToByteArray())
        w.u8(0)
        w.u8(0) // header padding to 24 bytes
        w.u8(1) // HasWeights
        w.u8(0) // HasDetailTexCoords
        w.vec3(0f, 0f, 0f) // position
        w.vec3(0f, 0f, 0f) // rotation
        w.u8(0) // rotation order
        w.vec3(1f, 1f, 1f) // scale
        w.u16(2) // vertices
        w.vec3(0f, 0f, 0f)
        w.vec3(1f, 0f, 0f) // coords
        w.vec3(0f, 0f, 1f)
        w.vec3(0f, 0f, 1f) // normals
        w.vec3(1f, 0f, 0f)
        w.vec3(1f, 0f, 0f) // binormals
        w.vec2(0f, 0f)
        w.vec2(1f, 1f) // tex coords
        w.f32(0.5f)
        w.f32(0.25f) // weights
        w.u16(1) // faces
        w.u16(0)
        w.u16(1)
        w.u16(0)
        w.u16(1) // skin joints
        w.name64("mPelvis")
        // Morph: Small_Butt, one vertex.
        w.name64("Small_Butt")
        w.s32(1)
        w.u32(1) // vertex index
        w.vec3(0f, 0f, 0.02f) // coord delta
        w.vec3(0f, 0f, 0f) // normal delta
        w.vec3(0f, 0f, 0f) // binormal delta
        w.vec2(0f, 0f) // tex coord delta
        // Morph: Breast_Gravity, one vertex.
        w.name64("Breast_Gravity")
        w.s32(1)
        w.u32(0)
        w.vec3(0f, -0.01f, 0f)
        w.vec3(0f, 0f, 0f)
        w.vec3(0f, 0f, 0f)
        w.vec2(0f, 0f)
        w.name64("End Morphs")
        // Remaps: vertex 0 is shared with vertex 1.
        w.s32(1)
        w.s32(0)
        w.s32(1)
        return w.bytes()
    }

    @Test fun parsesSyntheticMesh() {
        val mesh = LlmMesh.parse(syntheticLlm())
        assertNotNull(mesh)
        mesh!!
        assertEquals(2, mesh.numVertices)
        assertEquals(Vec3(1f, 0f, 0f), mesh.coords[1])
        assertEquals(0.25f, mesh.weights!![1], 0f)
        assertEquals(listOf("mPelvis"), mesh.jointNames)
        assertEquals(mapOf(0 to 1), mesh.sharedVerts)
        val butt = mesh.morphs.getValue("Small_Butt")
        assertEquals(1, butt.vertexIndices[0])
        assertEquals(0.02f, butt.totalDistortion, 1e-6f)
        assertEquals(0.02f, butt.maxDistortion, 1e-6f)
    }

    @Test fun synthesisesPhysicsClones() {
        val mesh = LlmMesh.parse(syntheticLlm())!!
        // Small_Butt -> two direction clones with the viewer's exact directions.
        val upDown = mesh.morphs.getValue("Butt_Physics_UpDown_Driven")
        assertEquals(Vec3(0f, 0f, 0.05f), upDown.coords[0])
        assertEquals(Vec3.ZERO, upDown.normals[0])
        val leftRight = mesh.morphs.getValue("Butt_Physics_LeftRight_Driven")
        assertEquals(Vec3(0f, 0.03f, 0f), leftRight.coords[0])
        // Clones carry the source's distortion stats verbatim.
        assertEquals(mesh.morphs.getValue("Small_Butt").totalDistortion, upDown.totalDistortion, 0f)
        // Breast_Gravity -> an exact duplicate under the physics name.
        val gravityClone = mesh.morphs.getValue("Breast_Physics_UpDown_Driven")
        assertEquals(Vec3(0f, -0.01f, 0f), gravityClone.coords[0])
        assertEquals(0, gravityClone.vertexIndices[0])
    }

    @Test fun morphLookupStripsDrivenSuffix() {
        val mesh = LlmMesh.parse(syntheticLlm())!!
        // getMorphData's fallback: "Small_Butt_Driven" resolves to "Small_Butt".
        assertNotNull(mesh.morphData("Small_Butt_Driven"))
        assertTrue(mesh.morphData("Small_Butt_Driven") === mesh.morphs.getValue("Small_Butt"))
        assertNull(mesh.morphData("No_Such_Morph"))
    }

    @Test fun rejectsNonMeshBytes() {
        assertNull(LlmMesh.parse(ByteArray(0)))
        assertNull(LlmMesh.parse("not a mesh at all, just text padding......".encodeToByteArray()))
        val truncated = syntheticLlm().copyOf(40)
        assertNull(LlmMesh.parse(truncated))
    }

    private fun minimalLlmWithMorphCount(
        count: Int,
        trailingBytes: Int = 0,
    ): ByteArray {
        val w = Writer()
        w.raw("Linden Binary Mesh 1.0".encodeToByteArray())
        w.u8(0)
        w.u8(0) // header padding to 24 bytes
        w.u8(0) // HasWeights
        w.u8(0) // HasDetailTexCoords
        w.vec3(0f, 0f, 0f) // position
        w.vec3(0f, 0f, 0f) // rotation
        w.u8(0) // rotation order
        w.vec3(1f, 1f, 1f) // scale
        w.u16(0) // vertices
        w.u16(0) // faces
        w.name64("test_morph")
        w.s32(count)
        if (trailingBytes > 0) {
            w.raw(ByteArray(trailingBytes))
        }
        return w.bytes()
    }

    @Test fun dropsMorphWithIntMaxVertexCountWithoutOom() {
        val malformed = minimalLlmWithMorphCount(Int.MAX_VALUE)
        assertEquals(135, malformed.size)
        val mesh = LlmMesh.parse(malformed)
        assertNotNull(mesh)
        assertFalse(mesh!!.morphs.containsKey("test_morph"))
    }

    @Test fun dropsMorphWhenVertexCountExceedsRemainingBytes() {
        // 2 morph vertices require 96 bytes; provide only 48 bytes.
        val truncatedMorph = minimalLlmWithMorphCount(count = 2, trailingBytes = 48)
        val mesh = LlmMesh.parse(truncatedMorph)
        assertNotNull(mesh)
        assertFalse(mesh!!.morphs.containsKey("test_morph"))
    }

    @Test fun acceptsEmptyMorphTargetWithZeroVertices() {
        val emptyMorph = minimalLlmWithMorphCount(count = 0)
        val mesh = LlmMesh.parse(emptyMorph)
        assertNotNull(mesh)
        val morph = mesh!!.morphs["test_morph"]
        assertNotNull(morph)
        assertEquals(0, morph!!.numIndices)
    }
}
