package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.net.Msg
import app.linkpoint.core.scene.GltfMaterial
import app.linkpoint.core.scene.MAX_RENDER_MATERIAL_IDS
import app.linkpoint.core.scene.MaterialOverride
import app.linkpoint.core.scene.ObjectChange
import app.linkpoint.core.scene.ObjectDecoder
import app.linkpoint.core.scene.PARAMS_RENDER_MATERIAL
import app.linkpoint.core.scene.ResolvedPbr
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.scene.parseRenderMaterialParams
import app.linkpoint.core.scene.renderMaterialPayload
import org.junit.Assert.*
import org.junit.Test

/**
 * Per-face base material ids (design §6, step 3b): the LLRenderMaterialParams
 * payload carried as ExtraParams type 0x80 in ObjectUpdate, and the override
 * → base asset → sDefault resolve it feeds.
 *
 * Wire form (F266.1, pinned official viewer cf58687,
 * llprimitive.cpp:2336–2362 + llprimitive.h:373–394): a U8 count of sparse
 * (U8 te_idx, UUID) pairs, at most 14 — NOT a U32 count of dense UUIDs.
 * A face with no entry has no material.
 */
class RenderMaterialParamsTest {
    private val idA = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val idB = Uuid.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")

    @Test fun renderMaterialParamTypeIs0x80() {
        // Pinned official viewer cf58687, indra/llprimitive/llprimitive.h:100–113
        // (anonymous enum in LLNetworkData). 0x50 is PARAMS_RESERVED, server-side.
        assertEquals(0x80, PARAMS_RENDER_MATERIAL)
    }

    @Test fun parsesSparsePairsByFaceIndex() {
        val ids = parseRenderMaterialParams(renderMaterialPayload(mapOf(0 to idA, 2 to idB)))
        assertEquals(mapOf(0 to idA, 2 to idB), ids)
        assertNull(ids[1]) // a face with no entry has no material
    }

    @Test fun twoFacePayloadIs35Bytes() {
        // The concrete real-world shape (F266.1): 1 count byte + 2 x (1 te_idx + 16 UUID).
        val bytes = renderMaterialPayload(mapOf(0 to idA, 3 to idB))
        assertEquals(35, bytes.size)
        assertEquals(2, bytes[0].toInt() and 0xFF)
        assertEquals(0, bytes[1].toInt() and 0xFF)
        assertEquals(3, bytes[18].toInt() and 0xFF)
        assertEquals(mapOf(0 to idA, 3 to idB), parseRenderMaterialParams(bytes))
    }

    @Test fun parsesZeroFaces() {
        assertTrue(parseRenderMaterialParams(renderMaterialPayload(emptyMap())).isEmpty())
    }

    @Test fun truncatedPayloadThrows() {
        assertThrows(IllegalArgumentException::class.java) { parseRenderMaterialParams(ByteArray(0)) }
        val short = renderMaterialPayload(mapOf(0 to idA, 1 to idB)).copyOf(10)
        assertThrows(IllegalArgumentException::class.java) { parseRenderMaterialParams(short) }
        // Count claims more pairs than the bytes hold.
        val lying = ByteArray(18).also { it[0] = 3; it[1] = 0 }
        assertThrows(IllegalArgumentException::class.java) { parseRenderMaterialParams(lying) }
        // Count over the viewer's 14-entry cap.
        val over = ByteArray(1 + 15 * 17).also { it[0] = 15 }
        assertThrows(IllegalArgumentException::class.java) { parseRenderMaterialParams(over) }
    }

    @Test fun maxEntriesEncodeAndParse() {
        val entries = (0 until MAX_RENDER_MATERIAL_IDS).associateWith { Uuid(100L, it.toLong()) }
        assertEquals(entries, parseRenderMaterialParams(renderMaterialPayload(entries)))
        assertThrows(IllegalArgumentException::class.java) {
            renderMaterialPayload((0..MAX_RENDER_MATERIAL_IDS).associateWith { Uuid(100L, it.toLong()) })
        }
    }

    @Test fun fullAndCompressedUpdatesCarryMaterialIds() {
        val ids = mapOf(0 to idA, 2 to idB)
        val spec = ObjectSpec(
            77, fullId = Uuid(5, 77), position = Vec3(10f, 20f, 30f),
            materialIds = ids,
        )
        for ((id, body) in listOf(Msg.ObjectUpdate to ObjectPackets.full(spec), Msg.ObjectUpdateCompressed to ObjectPackets.compressed(spec))) {
            val o = (ObjectDecoder.decode(id, body).single() as ObjectChange.Full).obj
            assertEquals(ids, o.materialIds)
        }
    }

    @Test fun sculptAndMaterialIdsRideTogether() {
        val spec = ObjectSpec(
            78, fullId = Uuid(5, 78), position = Vec3(1f, 2f, 3f),
            sculpt = Uuid(8, 8) to 5, materialIds = mapOf(1 to idB),
        )
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(spec)).single() as ObjectChange.Full).obj
        assertEquals(Uuid(8, 8), o.sculpt!!.assetId)
        assertEquals(mapOf(1 to idB), o.materialIds)
    }

    @Test fun objectsWithoutTheBlockHaveNoMaterialIds() {
        val spec = ObjectSpec(79, fullId = Uuid(5, 79), position = Vec3(0f, 0f, 0f))
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(spec)).single() as ObjectChange.Full).obj
        assertTrue(o.materialIds.isEmpty())
    }

    @Test fun resolvePrefersBaseAssetOverSDefault() {
        val json = """{"materials":[{"pbrMetallicRoughness":{"baseColorFactor":[0.5,0.25,0.125,1.0],"metallicFactor":0.2,"roughnessFactor":0.8}}]}"""
        val base = GltfMaterial.parseGltf(json)
        val resolved = ResolvedPbr.resolve(base, null)
        assertEquals(0.2f, resolved.metallic, 0.001f)
        assertEquals(0.8f, resolved.roughness, 0.001f)
        assertArrayEquals(floatArrayOf(0.5f, 0.25f, 0.125f, 1f), resolved.baseColor, 0.001f)
    }

    @Test fun resolveOverrideBeatsBaseAsset() {
        val json = """{"materials":[{"pbrMetallicRoughness":{"metallicFactor":0.2,"roughnessFactor":0.8}}]}"""
        val base = GltfMaterial.parseGltf(json)
        val override = MaterialOverride(metallicFactor = 0.9f)
        val resolved = ResolvedPbr.resolve(base, override)
        assertEquals(0.9f, resolved.metallic, 0.001f)
        assertEquals(0.8f, resolved.roughness, 0.001f) // untouched field still comes from the base asset
    }
}
