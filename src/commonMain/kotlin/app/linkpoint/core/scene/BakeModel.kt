package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/**
 * The local baker's data model: the platform-neutral shape of the official
 * viewer's tex-layer definitions (`LLTexLayerInfo` / `LLTexLayerSetInfo` in
 * lltexlayer.cpp at the avatar-kit pin, cc3888cf), the per-instance inputs a
 * caller resolves from worn wearables, and the bake result. The compositing
 * rules that consume this model live in [BakeCompositor]; the definitions
 * for the real avatar live in [BakeTables] (generated from `avatar_lad.xml`).
 */

/** An RGBA colour in floats, the core analogue of the viewer's LLColor4. */
data class BakeColor4(val r: Float, val g: Float, val b: Float, val a: Float) {
    /** LLColor4::clamp — every component into [0, 1]. */
    fun clamped(): BakeColor4 = BakeColor4(
        r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f), a.coerceIn(0f, 1f),
    )

    operator fun plus(o: BakeColor4) = BakeColor4(r + o.r, g + o.g, b + o.b, a + o.a)
    operator fun times(o: BakeColor4) = BakeColor4(r * o.r, g * o.g, b * o.b, a * o.a)

    companion object {
        val TRANSPARENT = BakeColor4(0f, 0f, 0f, 0f)
        val WHITE = BakeColor4(1f, 1f, 1f, 1f)

        /** The viewer's lerp(a, b, t) as used by OP_BLEND. */
        fun lerp(a: BakeColor4, b: BakeColor4, t: Float) = BakeColor4(
            a.r + (b.r - a.r) * t, a.g + (b.g - a.g) * t,
            a.b + (b.b - a.b) * t, a.a + (b.a - a.a) * t,
        )
    }
}

/** LLTexLayerParamColor::EColorOperation. */
enum class BakeColorOp { ADD, MULTIPLY, BLEND }

/** LLTexLayerInterface::ERenderPass. Only COLOR layers enter a bake composite. */
enum class BakeRenderPass { COLOR, BUMP }

/**
 * One `<param><param_color/></param>` of a layer (or of a global colour):
 * a colour ramp of 1–20 stops indexed by the param's effective weight
 * (`LLTexLayerParamColor::getNetColor`), combined into the layer's net
 * colour by [operation] (`LLTexLayer::calculateTexLayerColor`).
 *
 * [defaultWeight] is the LAD `value_default` clamped to [value_min,
 * value_max], or 0 when the attribute is absent (llvisualparam.cpp).
 * [wearableType] is the feeding wearable's WT_* id, or -1 (WT_INVALID).
 */
class BakeParamColorDef(
    val paramId: Int,
    val operation: BakeColorOp,
    val colors: List<BakeColor4>,
    val sex: AvatarSex,
    val defaultWeight: Float,
    val wearableType: Int,
)

/**
 * One `<param><param_alpha/></param>` of a layer: a mask contribution to the
 * layer's alpha mask (`LLTexLayerParamAlpha`). [staticImageFile] names the
 * alpha-gradient TGA when the param has one (a caller-resolved image key,
 * never bytes in the core); without one the param contributes its flat
 * effective weight. [domain] is the gradient ramp width for
 * `LLImageTGA::decodeAndProcess` (0 = step function).
 */
class BakeParamAlphaDef(
    val paramId: Int,
    val staticImageFile: String?,
    val multiplyBlend: Boolean,
    val skipIfZeroWeight: Boolean,
    val domain: Float,
    val sex: AvatarSex,
    val defaultWeight: Float,
    val wearableType: Int,
)

/**
 * One `<layer>` of a layer set (`LLTexLayerInfo`). [localTexture] is a
 * TextureIndex ordinal, or -1 when the layer has no local texture; a layer
 * WITH a local texture is user-settable in the viewer (a template cloned
 * once per worn wearable of that texture's wearable type). [fixedColor] is
 * (0,0,0,0) when the LAD carries no `fixed_color` — the viewer's default,
 * and its "no fixed colour" test is alpha != 0. [morphMasks] records the
 * layer's `<morph_mask>` names (name to invert): they feed the geometry
 * side channel (`applyMorphMask`, AV-7's territory), not the pixels, and
 * are carried so a caller can wire that channel; the baker does not read
 * them.
 */
class BakeLayerDef(
    val name: String,
    val renderPass: BakeRenderPass,
    val writeAllChannels: Boolean = false,
    val visibilityMask: Boolean = false,
    val globalColor: String? = null,
    val fixedColor: BakeColor4 = BakeColor4.TRANSPARENT,
    val localTexture: Int = -1,
    val localTextureAlphaOnly: Boolean = false,
    val staticImageFile: String? = null,
    val staticImageIsMask: Boolean = false,
    val paramColors: List<BakeParamColorDef> = emptyList(),
    val paramAlphas: List<BakeParamAlphaDef> = emptyList(),
    val morphMasks: List<Pair<String, Boolean>> = emptyList(),
)

/**
 * One `<layer_set>` (`LLTexLayerSetInfo`): the composite target for one bake
 * channel. [width]/[height] are the LAD composite size (2048×2048, eyes
 * 512×512); [clearAlpha] defaults true in the viewer and in the LAD.
 * [staticAlphaFile] names an optional whole-set alpha replacement image
 * (no layer set in the current LAD carries one).
 */
class BakeLayerSetDef(
    val channel: Int,
    val bodyRegion: String,
    val width: Int,
    val height: Int,
    val clearAlpha: Boolean = true,
    val staticAlphaFile: String? = null,
    val layers: List<BakeLayerDef> = emptyList(),
)

/**
 * One layer ready to composite: its definition plus everything the caller
 * resolved for this instance. Template layers produce one instance per
 * worn wearable, in worn order; fixed layers produce exactly one.
 *
 * [image] is the instance's local texture (null = none available — the
 * viewer draws nothing for the layer's texture step; a texture whose id is
 * IMG_DEFAULT_AVATAR is likewise treated as no texture by the viewer, so
 * callers pass null for it). [staticImage] is the decoded image for the
 * definition's static file key. [alphaImages] maps an alpha param's id to
 * its decoded gradient image (single-component values). [paramWeights]
 * carries current weights in param units by param id; an absent id reads
 * as the definition's default weight. [invisible] marks a mask instance
 * whose local texture is IMG_INVISIBLE (the whole set renders invisible).
 */
class BakeLayerInstance(
    val def: BakeLayerDef,
    val image: BakeImage? = null,
    val staticImage: BakeImage? = null,
    val alphaImages: Map<Int, BakeImage> = emptyMap(),
    val paramWeights: Map<Int, Float> = emptyMap(),
    val invisible: Boolean = false,
)

/**
 * One channel's bake: the composited RGBA image at the layer set's size,
 * whether the set was visible at all, and the claim the result makes —
 * the TextureEntry slot ([textureIndex]) a renderer fills with it and the
 * IMG_USE_BAKED_* placeholder ([magicId]) that asks for it. A local bake
 * has no server-issued asset UUID; the claim is the slot + placeholder
 * pair, exactly what `BakedTexture` (the AV-4 dictionary) records.
 */
class BakeChannelResult(
    val channel: Int,
    val image: BakeImage,
    val visible: Boolean,
    val textureIndex: Int,
    val magicId: Uuid,
)
