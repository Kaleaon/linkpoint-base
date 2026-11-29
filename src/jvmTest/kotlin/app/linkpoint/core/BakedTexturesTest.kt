package app.linkpoint.core

import app.linkpoint.core.net.AppearanceDataBlock
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.scene.AppearanceTextureEntry
import app.linkpoint.core.scene.AppearanceTextures
import app.linkpoint.core.scene.AvatarAppearanceStore
import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.IMG_DEFAULT
import app.linkpoint.core.scene.IMG_DEFAULT_AVATAR
import app.linkpoint.core.scene.TextureIndex
import app.linkpoint.core.scene.WearableType
import app.linkpoint.base.Uuid
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-4: the Bakes-on-Mesh dictionary tables and the appearance TextureEntry
 * reader, checked against the avatar-kit's verified captures (official
 * viewer llavatarappearancedefines.h @ 26.5.1; vectors doc B3/B4).
 */
class BakedTexturesTest {

    // ------------------------------------------------------------------
    // Tables
    // ------------------------------------------------------------------

    @Test fun textureIndexTableIsThe45ViewerSlotsInOrder() {
        assertEquals(45, TextureIndex.NUM_INDICES)
        assertEquals(45, TextureIndex.entries.size)
        TextureIndex.entries.forEachIndexed { i, entry -> assertEquals(i, entry.index) }
        assertEquals(TextureIndex.TEX_HEAD_BAKED, TextureIndex.fromIndex(8))
        assertEquals(TextureIndex.TEX_EYES_BAKED, TextureIndex.fromIndex(11))
        assertEquals(TextureIndex.TEX_AUX3_BAKED, TextureIndex.fromIndex(44))
        assertNull(TextureIndex.fromIndex(45))
        assertNull(TextureIndex.fromIndex(-1))
    }

    @Test fun bakedTableIsThe11ChannelsMappedToTheirSlots() {
        assertEquals(11, BakedTexture.NUM_INDICES)
        assertEquals(11, BakedTexture.entries.size)
        BakedTexture.entries.forEachIndexed { i, bake ->
            assertEquals(i, bake.index)
            assertEquals(bake, BakedTexture.fromIndex(i))
            assertEquals(bake, BakedTexture.fromTextureIndex(bake.textureIndex))
            assertTrue(bake.textureIndex.isBakedOutput)
        }
        assertEquals(BakedTexture.BAKED_EYES, BakedTexture.fromTextureIndex(TextureIndex.TEX_EYES_BAKED))
        assertNull(BakedTexture.fromTextureIndex(TextureIndex.TEX_HAIR))
    }

    @Test fun bakedLocalsMatchTheDictionary() {
        assertEquals(
            listOf(TextureIndex.TEX_HEAD_BODYPAINT, TextureIndex.TEX_HEAD_TATTOO, TextureIndex.TEX_HEAD_UNIVERSAL_TATTOO, TextureIndex.TEX_HEAD_ALPHA),
            BakedTexture.BAKED_HEAD.localTextures,
        )
        assertEquals(9, BakedTexture.BAKED_LOWER.localTextures.size)
        assertEquals(
            listOf(TextureIndex.TEX_EYES_IRIS, TextureIndex.TEX_EYES_TATTOO, TextureIndex.TEX_EYES_ALPHA),
            BakedTexture.BAKED_EYES.localTextures,
        )
        // The aux / left-arm / left-leg channels are tattoo-only — and the
        // dictionary feeds those tattoo slots from WT_UNIVERSAL, not
        // WT_TATTOO (llavatarappearancedefines.cpp at pin cc3888cf;
        // corrected 2026-11-28 by the AV-8 baker cross-check).
        for (bake in listOf(BakedTexture.BAKED_LEFT_ARM, BakedTexture.BAKED_LEFT_LEG, BakedTexture.BAKED_AUX1, BakedTexture.BAKED_AUX2, BakedTexture.BAKED_AUX3)) {
            assertEquals(1, bake.localTextures.size)
            assertEquals(WearableType.UNIVERSAL, bake.localTextures[0].wearableType)
            assertFalse(bake.dictionaryUsed)
        }
        // Every local texture is fed by some wearable; no local is a baked output.
        for (bake in BakedTexture.entries) for (local in bake.localTextures) {
            assertNotNull(local.wearableType)
            assertFalse(local.isBakedOutput)
        }
    }

    @Test fun wearableFeedingMatchesTheViewer() {
        assertEquals(WearableType.SKIN, TextureIndex.TEX_HEAD_BODYPAINT.wearableType)
        assertEquals(WearableType.SKIN, TextureIndex.TEX_LOWER_BODYPAINT.wearableType)
        assertEquals(WearableType.SHIRT, TextureIndex.TEX_UPPER_SHIRT.wearableType)
        assertEquals(WearableType.EYES, TextureIndex.TEX_EYES_IRIS.wearableType)
        assertEquals(WearableType.ALPHA, TextureIndex.TEX_HEAD_ALPHA.wearableType)
        assertEquals(WearableType.UNIVERSAL, TextureIndex.TEX_LEFT_LEG_TATTOO.wearableType)
        assertEquals(WearableType.UNIVERSAL, TextureIndex.TEX_UPPER_UNIVERSAL_TATTOO.wearableType)
        assertEquals(
            setOf(WearableType.SKIN, WearableType.TATTOO, WearableType.UNIVERSAL, WearableType.ALPHA),
            BakedTexture.BAKED_HEAD.wearableTypes,
        )
        assertEquals(setOf(WearableType.UNIVERSAL), BakedTexture.BAKED_AUX3.wearableTypes)
        // WT_* ids: 0..16 in declaration order, COUNT 17.
        assertEquals(17, WearableType.COUNT)
        WearableType.entries.forEachIndexed { i, type -> assertEquals(i, type.id) }
        assertEquals(WearableType.UNIVERSAL, WearableType.fromId(16))
        assertNull(WearableType.fromId(255))
    }

    @Test fun magicIdsAreTheViewerPlaceholders() {
        assertEquals(Uuid.fromString("5a9f4a74-30f2-821c-b88d-70499d3e7183"), BakedTexture.BAKED_HEAD.magicId)
        assertEquals(Uuid.fromString("edd51b77-fc10-ce7a-4b3d-011dfc349e4f"), BakedTexture.BAKED_AUX3.magicId)
        assertEquals(11, BakedTexture.entries.map { it.magicId }.toSet().size)
        for (bake in BakedTexture.entries) {
            assertEquals(bake, BakedTexture.forMagicId(bake.magicId))
            assertTrue(BakedTexture.isBakedImageId(bake.magicId))
        }
        assertFalse(BakedTexture.isBakedImageId(IMG_DEFAULT_AVATAR))
        assertNull(BakedTexture.forMagicId(Uuid(1, 2)))
    }

    // ------------------------------------------------------------------
    // The appearance TextureEntry reader
    // ------------------------------------------------------------------

    private fun uuidBytes(id: Uuid): ByteArray {
        val out = ByteArray(16)
        var msb = id.mostSignificantBits; var lsb = id.leastSignificantBits
        for (i in 15 downTo 8) { out[i] = (lsb and 0xFF).toByte(); lsb = lsb ushr 8 }
        for (i in 7 downTo 0) { out[i] = (msb and 0xFF).toByte(); msb = msb ushr 8 }
        return out
    }

    private fun bitfield(faces: Set<Int>): ByteArray {
        var value = 0L
        for (f in faces) value = value or (1L shl f)
        if (value == 0L) return byteArrayOf(0)
        var bytes = 1
        var v = value
        while (v >= 0x80) { v = v ushr 7; bytes++ }
        val out = ByteArray(bytes)
        for (i in 0 until bytes) {
            val shift = 7 * (bytes - 1 - i)
            var b = ((value ushr shift) and 0x7F).toInt()
            if (i < bytes - 1) b = b or 0x80
            out[i] = b.toByte()
        }
        return out
    }

    /** Pack an appearance TE blob the way a sender does: default, exceptions, zero terminator, then later sections. */
    private fun teBlob(default: Uuid, exceptions: List<Pair<Set<Int>, Uuid>>, trailing: ByteArray = byteArrayOf()): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(uuidBytes(default))
        for ((faces, id) in exceptions) {
            out.write(bitfield(faces))
            out.write(uuidBytes(id))
        }
        out.write(0) // zero bitfield terminates the texture section
        out.write(trailing)
        return out.toByteArray()
    }

    private val defaultTex = Uuid(1000, 1)
    private val headBaked = Uuid(1000, 8)
    private val upperLowerEyes = Uuid(1000, 9)
    private val aux3Baked = Uuid(1000, 44)

    @Test fun defaultOnlyBlobResolvesEverySlotToTheDefault() {
        val textures = AppearanceTextureEntry.parse(teBlob(defaultTex, emptyList()))
        assertEquals(defaultTex, textures.defaultTextureId)
        assertEquals(defaultTex, textures.texture(TextureIndex.TEX_HAIR))
        assertEquals(defaultTex, textures.baked(BakedTexture.BAKED_HEAD))
        assertEquals(11, textures.bakedTextures.size)
        assertTrue(textures.explicitTextures.isEmpty())
    }

    @Test fun exceptionsDecodePerIndexAndLaterSectionsAreIgnored() {
        val blob = teBlob(
            defaultTex,
            listOf(
                setOf(8) to headBaked,
                setOf(9, 10, 11) to upperLowerEyes,
                setOf(44) to aux3Baked,
            ),
            trailing = ByteArray(53) { 0x55 }, // colour/repeat/… sections: not the reader's business
        )
        val textures = AppearanceTextureEntry.parse(blob)
        assertEquals(headBaked, textures.baked(BakedTexture.BAKED_HEAD))
        assertEquals(upperLowerEyes, textures.baked(BakedTexture.BAKED_UPPER))
        assertEquals(upperLowerEyes, textures.baked(BakedTexture.BAKED_LOWER))
        assertEquals(upperLowerEyes, textures.baked(BakedTexture.BAKED_EYES))
        assertEquals(aux3Baked, textures.baked(BakedTexture.BAKED_AUX3))
        assertEquals(defaultTex, textures.texture(TextureIndex.TEX_SKIRT)) // fallback
        assertEquals(5, textures.explicitTextures.size)
    }

    @Test fun shortAndEmptyBlobsDecodeToEmpty() {
        assertEquals(AppearanceTextures.EMPTY, AppearanceTextureEntry.parse(ByteArray(0)))
        assertEquals(AppearanceTextures.EMPTY, AppearanceTextureEntry.parse(byteArrayOf(1, 2, 3)))
        assertEquals(AppearanceTextures.EMPTY, AppearanceTextureEntry.parse(ByteArray(15)))
    }

    @Test fun aTruncatedExceptionMakesTheWholeEntryEmpty() {
        val out = ByteArrayOutputStream()
        out.write(uuidBytes(defaultTex))
        out.write(bitfield(setOf(8)))
        out.write(ByteArray(8)) // half a UUID
        assertEquals(AppearanceTextures.EMPTY, AppearanceTextureEntry.parse(out.toByteArray()))
    }

    @Test fun aBlobEndingAfterAnExceptionStillDecodes() {
        // No zero terminator and no later sections: exhaustion ends the section.
        val out = ByteArrayOutputStream()
        out.write(uuidBytes(defaultTex))
        out.write(bitfield(setOf(8)))
        out.write(uuidBytes(headBaked))
        val textures = AppearanceTextureEntry.parse(out.toByteArray())
        assertEquals(headBaked, textures.baked(BakedTexture.BAKED_HEAD))
    }

    @Test fun anExplicitZeroOverridesTheDefault() {
        val blob = teBlob(defaultTex, listOf(setOf(8) to Uuid(0, 0)))
        val textures = AppearanceTextureEntry.parse(blob)
        assertNull(textures.baked(BakedTexture.BAKED_HEAD))
        assertNull(textures.texture(TextureIndex.TEX_HEAD_BAKED))
        assertEquals(defaultTex, textures.texture(TextureIndex.TEX_HAIR)) // other slots still fall back
    }

    @Test fun aRepeatedFaceTakesTheLastValue() {
        val blob = teBlob(defaultTex, listOf(setOf(8) to Uuid(7, 7), setOf(8) to headBaked))
        assertEquals(headBaked, AppearanceTextureEntry.parse(blob).baked(BakedTexture.BAKED_HEAD))
    }

    @Test fun resolveBakedTextureIdSubstitutesPlaceholders() {
        val textures = AppearanceTextureEntry.parse(teBlob(defaultTex, listOf(setOf(8) to headBaked)))
        assertEquals(headBaked, textures.resolveBakedTextureId(BakedTexture.BAKED_HEAD.magicId))
        // No bake for AUX1 in this block: the placeholder falls back to IMG_DEFAULT.
        // (The default face is not a bake — substitution reads the channel's own slot.)
        val noDefault = AppearanceTextures(null, mapOf(TextureIndex.TEX_HEAD_BAKED to headBaked))
        assertEquals(IMG_DEFAULT, noDefault.resolveBakedTextureId(BakedTexture.BAKED_AUX1.magicId))
        val plain = Uuid(42, 42)
        assertEquals(plain, textures.resolveBakedTextureId(plain))
    }

    // ------------------------------------------------------------------
    // AV-3 store integration: accepted appearances now carry decoded textures
    // ------------------------------------------------------------------

    @Test fun anAcceptedAppearanceCarriesDecodedTextures() {
        val agent = UUID(101, 202)
        val store = AvatarAppearanceStore { UUID(303, 404) }
        val params = MutableList(253) { 0 }
        params[251] = 1 // AppearanceMessage_Version slot
        val blob = teBlob(defaultTex, listOf(setOf(8) to headBaked, setOf(20) to Uuid(1000, 20)))
        val message = Incoming.AvatarAppearance(
            agent, false, blob, params,
            listOf(AppearanceDataBlock(1, 100, 0)),
            listOf(floatArrayOf(0f, 0f, 0f)),
            emptyList(),
        )
        assertTrue(store.apply(message))
        val state = store.appearance(agent)!!
        assertArrayEquals(blob, state.textureEntry) // raw block kept for AV-6's repack
        assertEquals(headBaked, state.textures.baked(BakedTexture.BAKED_HEAD))
        assertEquals(Uuid(1000, 20), state.textures.baked(BakedTexture.BAKED_HAIR))
        assertEquals(defaultTex, state.textures.texture(TextureIndex.TEX_EYES_IRIS))
    }
}
