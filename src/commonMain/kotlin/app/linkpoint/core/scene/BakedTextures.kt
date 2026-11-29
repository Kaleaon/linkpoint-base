package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/**
 * The Bakes-on-Mesh dictionary: the core tables every appearance consumer
 * shares, transcribed from the official viewer's
 * `llavatarappearancedefines.h` / `LLAvatarAppearanceDictionary`
 * (avatar-kit captures: baked-textures/avatar-bom-anim-vectors.md B3/B4/B7
 * and heritage/phase3-implementation-checklist-prior.md §2, re-pinned at
 * viewer release 26.5.1).
 *
 * Deliberately absent: the per-bake "wearables hash" UUIDs two in-house
 * sources carry (LibreMetaverse's BAKED_TEXTURE_HASH vs the dictionary's
 * BakedEntry hash names — the values disagree, and the current viewer has
 * no reader for either: nothing uses them as a texture, a default, or a
 * lookup key). Recording a table no consumer may read would invite misuse;
 * the central-bake flow (see [CentralBake]) needs only cof_version and the
 * reply's texture list.
 */

/** Wearable types (`LLWearableType::EType`): WT_SHAPE 0 … WT_UNIVERSAL 16, WT_COUNT 17. */
enum class WearableType(val id: Int) {
    SHAPE(0), SKIN(1), HAIR(2), EYES(3), SHIRT(4), PANTS(5), SHOES(6), SOCKS(7),
    JACKET(8), GLOVES(9), UNDERSHIRT(10), UNDERPANTS(11), SKIRT(12), ALPHA(13),
    TATTOO(14), PHYSICS(15), UNIVERSAL(16);

    companion object {
        const val COUNT: Int = 17
        const val INVALID: Int = 255
        const val NONE: Int = -1
        fun fromId(id: Int): WearableType? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The 45 texture indices of an avatar TextureEntry (`ETextureIndex`,
 * TEX_NUM_INDICES = 45; TEX_INVALID = -1 has no entry here). A face index
 * in the appearance TextureEntry block IS one of these ordinals.
 *
 * [wearableType] is the wearable that feeds the slot (`Textures::Textures()`):
 * body paints to WT_SKIN, the *_ALPHA slots to WT_ALPHA. The tattoo-named
 * slots split in the dictionary: head/upper/lower *_TATTOO feed WT_TATTOO,
 * while skirt/hair/eyes/left-arm/left-leg/aux *_TATTOO are assigned
 * WT_UNIVERSAL, as are the *_UNIVERSAL_TATTOO slots (verified against
 * llavatarappearancedefines.cpp at pin cc3888cf by the baker's table
 * cross-check, AV-8 — an earlier transcription had all of them as
 * WT_TATTOO). Baked-output slots are fed by no wearable and carry null.
 */
enum class TextureIndex(val index: Int, val wearableType: WearableType?) {
    TEX_HEAD_BODYPAINT(0, WearableType.SKIN),
    TEX_UPPER_SHIRT(1, WearableType.SHIRT),
    TEX_LOWER_PANTS(2, WearableType.PANTS),
    TEX_EYES_IRIS(3, WearableType.EYES),
    TEX_HAIR(4, WearableType.HAIR),
    TEX_UPPER_BODYPAINT(5, WearableType.SKIN),
    TEX_LOWER_BODYPAINT(6, WearableType.SKIN),
    TEX_LOWER_SHOES(7, WearableType.SHOES),
    TEX_HEAD_BAKED(8, null),
    TEX_UPPER_BAKED(9, null),
    TEX_LOWER_BAKED(10, null),
    TEX_EYES_BAKED(11, null),
    TEX_LOWER_SOCKS(12, WearableType.SOCKS),
    TEX_UPPER_JACKET(13, WearableType.JACKET),
    TEX_LOWER_JACKET(14, WearableType.JACKET),
    TEX_UPPER_GLOVES(15, WearableType.GLOVES),
    TEX_UPPER_UNDERSHIRT(16, WearableType.UNDERSHIRT),
    TEX_LOWER_UNDERPANTS(17, WearableType.UNDERPANTS),
    TEX_SKIRT(18, WearableType.SKIRT),
    TEX_SKIRT_BAKED(19, null),
    TEX_HAIR_BAKED(20, null),
    TEX_LOWER_ALPHA(21, WearableType.ALPHA),
    TEX_UPPER_ALPHA(22, WearableType.ALPHA),
    TEX_HEAD_ALPHA(23, WearableType.ALPHA),
    TEX_EYES_ALPHA(24, WearableType.ALPHA),
    TEX_HAIR_ALPHA(25, WearableType.ALPHA),
    TEX_HEAD_TATTOO(26, WearableType.TATTOO),
    TEX_UPPER_TATTOO(27, WearableType.TATTOO),
    TEX_LOWER_TATTOO(28, WearableType.TATTOO),
    TEX_HEAD_UNIVERSAL_TATTOO(29, WearableType.UNIVERSAL),
    TEX_UPPER_UNIVERSAL_TATTOO(30, WearableType.UNIVERSAL),
    TEX_LOWER_UNIVERSAL_TATTOO(31, WearableType.UNIVERSAL),
    TEX_SKIRT_TATTOO(32, WearableType.UNIVERSAL),
    TEX_HAIR_TATTOO(33, WearableType.UNIVERSAL),
    TEX_EYES_TATTOO(34, WearableType.UNIVERSAL),
    TEX_LEFT_ARM_TATTOO(35, WearableType.UNIVERSAL),
    TEX_LEFT_LEG_TATTOO(36, WearableType.UNIVERSAL),
    TEX_AUX1_TATTOO(37, WearableType.UNIVERSAL),
    TEX_AUX2_TATTOO(38, WearableType.UNIVERSAL),
    TEX_AUX3_TATTOO(39, WearableType.UNIVERSAL),
    TEX_LEFT_ARM_BAKED(40, null),
    TEX_LEFT_LEG_BAKED(41, null),
    TEX_AUX1_BAKED(42, null),
    TEX_AUX2_BAKED(43, null),
    TEX_AUX3_BAKED(44, null);

    /** True for the eleven baked-output slots (the complement of the local textures). */
    val isBakedOutput: Boolean get() = wearableType == null

    companion object {
        const val NUM_INDICES: Int = 45
        fun fromIndex(index: Int): TextureIndex? = entries.firstOrNull { it.index == index }
    }
}

/**
 * The eleven bake channels (`EBakedTextureIndex`, BAKED_NUM_INDICES = 11),
 * each with the TextureEntry slot its result lands in, the local textures
 * that composite into it (dictionary order), its scratch size, and the
 * dictionary's isUsed flag. The flag's code-level gating was never verified
 * in the captures — it is recorded as dictionary data, not interpreted:
 * the aux / left-arm / left-leg channels are registered channels with
 * tattoo-only locals, not inactive ones.
 *
 * [magicId] is the IMG_USE_BAKED_* placeholder: a mesh face carrying it
 * renders the owning avatar's baked texture for this channel instead of a
 * standalone asset (`LLViewerObject::getBakedTextureForMagicId`).
 */
enum class BakedTexture(
    val index: Int,
    val textureIndex: TextureIndex,
    val localTextures: List<TextureIndex>,
    val width: Int,
    val height: Int,
    val dictionaryUsed: Boolean,
    val magicId: Uuid,
) {
    BAKED_HEAD(
        0, TextureIndex.TEX_HEAD_BAKED,
        listOf(TextureIndex.TEX_HEAD_BODYPAINT, TextureIndex.TEX_HEAD_TATTOO, TextureIndex.TEX_HEAD_UNIVERSAL_TATTOO, TextureIndex.TEX_HEAD_ALPHA),
        512, 512, true, Uuid.fromString("5a9f4a74-30f2-821c-b88d-70499d3e7183"),
    ),
    BAKED_UPPER(
        1, TextureIndex.TEX_UPPER_BAKED,
        listOf(
            TextureIndex.TEX_UPPER_SHIRT, TextureIndex.TEX_UPPER_BODYPAINT, TextureIndex.TEX_UPPER_JACKET,
            TextureIndex.TEX_UPPER_GLOVES, TextureIndex.TEX_UPPER_UNDERSHIRT, TextureIndex.TEX_UPPER_TATTOO,
            TextureIndex.TEX_UPPER_UNIVERSAL_TATTOO, TextureIndex.TEX_UPPER_ALPHA,
        ),
        512, 512, true, Uuid.fromString("ae2de45c-d252-50b8-5c6e-19f39ce79317"),
    ),
    BAKED_LOWER(
        2, TextureIndex.TEX_LOWER_BAKED,
        listOf(
            TextureIndex.TEX_LOWER_PANTS, TextureIndex.TEX_LOWER_BODYPAINT, TextureIndex.TEX_LOWER_SHOES,
            TextureIndex.TEX_LOWER_SOCKS, TextureIndex.TEX_LOWER_JACKET, TextureIndex.TEX_LOWER_UNDERPANTS,
            TextureIndex.TEX_LOWER_TATTOO, TextureIndex.TEX_LOWER_UNIVERSAL_TATTOO, TextureIndex.TEX_LOWER_ALPHA,
        ),
        512, 512, true, Uuid.fromString("24daea5f-0539-cfcf-047f-fbc40b2786ba"),
    ),
    BAKED_EYES(
        3, TextureIndex.TEX_EYES_BAKED,
        listOf(TextureIndex.TEX_EYES_IRIS, TextureIndex.TEX_EYES_TATTOO, TextureIndex.TEX_EYES_ALPHA),
        128, 128, true, Uuid.fromString("52cc6bb6-2ee5-e632-d3ad-50197b1dcb8a"),
    ),
    BAKED_SKIRT(
        4, TextureIndex.TEX_SKIRT_BAKED,
        listOf(TextureIndex.TEX_SKIRT, TextureIndex.TEX_SKIRT_TATTOO),
        256, 256, true, Uuid.fromString("43529ce8-7faa-ad92-165a-bc4078371687"),
    ),
    BAKED_HAIR(
        5, TextureIndex.TEX_HAIR_BAKED,
        listOf(TextureIndex.TEX_HAIR, TextureIndex.TEX_HAIR_TATTOO, TextureIndex.TEX_HAIR_ALPHA),
        256, 256, true, Uuid.fromString("09aac1fb-6bce-0bee-7d44-caac6dbb6c63"),
    ),
    BAKED_LEFT_ARM(
        6, TextureIndex.TEX_LEFT_ARM_BAKED,
        listOf(TextureIndex.TEX_LEFT_ARM_TATTOO),
        256, 256, false, Uuid.fromString("ff62763f-d60a-9855-890b-0c96f8f8cd98"),
    ),
    BAKED_LEFT_LEG(
        7, TextureIndex.TEX_LEFT_LEG_BAKED,
        listOf(TextureIndex.TEX_LEFT_LEG_TATTOO),
        256, 256, false, Uuid.fromString("8e915e25-31d1-cc95-ae08-d58a47488251"),
    ),
    BAKED_AUX1(
        8, TextureIndex.TEX_AUX1_BAKED,
        listOf(TextureIndex.TEX_AUX1_TATTOO),
        512, 512, false, Uuid.fromString("9742065b-19b5-297c-858a-29711d539043"),
    ),
    BAKED_AUX2(
        9, TextureIndex.TEX_AUX2_BAKED,
        listOf(TextureIndex.TEX_AUX2_TATTOO),
        512, 512, false, Uuid.fromString("03642e83-2bd1-4eb9-34b4-4c47ed586d2d"),
    ),
    BAKED_AUX3(
        10, TextureIndex.TEX_AUX3_BAKED,
        listOf(TextureIndex.TEX_AUX3_TATTOO),
        512, 512, false, Uuid.fromString("edd51b77-fc10-ce7a-4b3d-011dfc349e4f"),
    );

    /** The wearable types feeding this channel, derived from its local textures. */
    val wearableTypes: Set<WearableType> get() = localTextures.mapNotNull { it.wearableType }.toSet()

    companion object {
        const val NUM_INDICES: Int = 11

        fun fromIndex(index: Int): BakedTexture? = entries.firstOrNull { it.index == index }

        /** The channel whose baked result lands in [index], or null for a local texture slot. */
        fun fromTextureIndex(index: TextureIndex): BakedTexture? = entries.firstOrNull { it.textureIndex == index }

        /** The channel a placeholder UUID stands for (`assetIdToBakedTextureIndex`), or null. */
        fun forMagicId(id: Uuid): BakedTexture? = entries.firstOrNull { it.magicId == id }

        /** True when [id] is one of the eleven IMG_USE_BAKED_* placeholders (`isBakedImageId`). */
        fun isBakedImageId(id: Uuid): Boolean = forMagicId(id) != null
    }
}

/**
 * IMG_DEFAULT_AVATAR: the viewer's "no bake yet" value for every bake slot
 * (LLAvatarAppearance initialises mLastTextureID to it; the SSB
 * not-baked-yet check compares against it). Also the default avatar texture
 * of the vectors doc's B5.
 */
val IMG_DEFAULT_AVATAR: Uuid = Uuid.fromString("c228d1cf-4b5d-4ba8-84f4-899a0796aa97")

/**
 * IMG_DEFAULT (indra_constants.cpp): what `getBakedTextureForMagicId` falls
 * back to when the owning avatar has no baked texture for a placeholder.
 */
val IMG_DEFAULT: Uuid = Uuid.fromString("d2114404-dd59-4a4d-8e6c-49359e91bbf0")

/** The one shared bake scratch size (llavatarappearancedefines): 2048×2048, per-layer cap 2048. */
const val BAKE_SCRATCH_WIDTH: Int = 2048
const val BAKE_SCRATCH_HEIGHT: Int = 2048
