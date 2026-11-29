package app.linkpoint.core

import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.BakeTables
import app.linkpoint.core.scene.TextureIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The generated baker tables (BakeTables) against their two independent
 * in-repo sources: the AV-4 dictionary in BakedTextures.kt (itself
 * transcribed from llavatarappearancedefines) and the LAD facts counted
 * directly from the kit's avatar_lad.xml at pin cc3888cf.
 */
class BakeTablesTest {

    @Test
    fun elevenLayerSetsInChannelOrder() {
        assertEquals(11, BakeTables.LAYER_SETS.size)
        val regions = listOf(
            "head", "upper_body", "lower_body", "eyes", "skirt", "hair",
            "leftarm", "leftleg", "aux1", "aux2", "aux3",
        )
        for ((i, set) in BakeTables.LAYER_SETS.withIndex()) {
            assertEquals(i, set.channel)
            assertEquals(regions[i], set.bodyRegion)
            assertEquals(if (set.bodyRegion == "eyes") 512 else 2048, set.width)
            assertEquals(set.width, set.height)
        }
        // clear_alpha is false exactly on these sets in the LAD.
        val noClear = setOf("hair", "skirt", "leftarm", "leftleg", "aux1", "aux2", "aux3")
        for (set in BakeTables.LAYER_SETS) {
            assertEquals(set.bodyRegion !in noClear, set.clearAlpha)
            assertEquals(null, set.staticAlphaFile)
        }
    }

    @Test
    fun channelClaimsAgreeWithTheBakedTextureDictionary() {
        assertEquals(11, BakeTables.CHANNEL_CLAIMS.size)
        for (entry in BakedTexture.entries) {
            val (slot, magic) = BakeTables.CHANNEL_CLAIMS[entry.index]
            assertEquals("channel ${entry.index} slot", entry.textureIndex.index, slot)
            assertEquals("channel ${entry.index} magic", entry.magicId.toString(), magic.toString())
        }
    }

    @Test
    fun textureWearableTypesAgreeWithTheDictionary() {
        assertEquals(45, BakeTables.TEXTURE_WEARABLE_TYPES.size)
        for (tex in TextureIndex.entries) {
            assertEquals(
                "slot ${tex.name}",
                tex.wearableType?.id ?: -1,
                BakeTables.TEXTURE_WEARABLE_TYPES[tex.index],
            )
        }
    }

    @Test
    fun layerAndParamCountsMatchTheLad() {
        var layers = 0
        var params = 0
        for (set in BakeTables.LAYER_SETS) {
            layers += set.layers.size
            for (layer in set.layers) {
                params += layer.paramColors.size + layer.paramAlphas.size
                assertTrue("layer ${layer.name} texture", layer.localTexture in -1..44)
                for (p in layer.paramColors) assertTrue("ramp size", p.colors.size in 1..20)
            }
        }
        assertEquals(93, layers)
        assertEquals(193, params)
    }

    @Test
    fun globalColoursAreTheLadsThree() {
        assertEquals(setOf("skin_color", "hair_color", "eye_color"), BakeTables.GLOBAL_COLORS.keys)
        assertEquals(listOf(111, 110, 108), BakeTables.GLOBAL_COLORS.getValue("skin_color").map { it.paramId })
        assertEquals(listOf(114, 113, 115, 112), BakeTables.GLOBAL_COLORS.getValue("hair_color").map { it.paramId })
        assertEquals(listOf(99, 98), BakeTables.GLOBAL_COLORS.getValue("eye_color").map { it.paramId })
    }

    @Test
    fun knownLayersCarryTheirSources() {
        val head = BakeTables.LAYER_SETS[0]
        // The head set's bodypaint layer templates over TEX_HEAD_BODYPAINT (0).
        assertTrue(head.layers.any { it.localTexture == 0 })
        // Some layer in the avatar resolves its colour from the skin global.
        assertTrue(BakeTables.LAYER_SETS.any { set -> set.layers.any { it.globalColor == "skin_color" } })
        // Every layer set has at least one colour-pass layer.
        for (set in BakeTables.LAYER_SETS) {
            assertTrue(set.bodyRegion, set.layers.isNotEmpty())
        }
    }
}
