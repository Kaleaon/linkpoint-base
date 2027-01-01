package app.linkpoint.core.scene

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The local Bakes-on-Mesh compositing baker: the core-compute equivalent of
 * the official viewer's LLTexLayerSet machinery, reimplemented from the
 * viewer sources at the avatar-kit pin (cc3888cf) — `lltexlayer.cpp`,
 * `lltexlayerparams.cpp`, `lltexglobalcolor.cpp`, the blend table in
 * `llrender.cpp`, the discard rule in `interface/alphamaskF.glsl`, and
 * `LLImageTGA::decodeAndProcess` in `llimagetga.cpp`. The viewer is the
 * spec; nothing here is ported line-by-line, but every rule below names its
 * source. This is the local baker only: own-avatar baking on the Linden
 * grid is central (see [CentralBake]); this engine serves local preview
 * and the legacy/OpenSim path the design records.
 *
 * The composite, per layer set (LLTexLayerSet::render):
 *  1. The buffer starts at (0, 0, 0, 1).
 *  2. If any visibility-mask instance's local texture is IMG_INVISIBLE,
 *     the whole set is invisible: the result is (0, 0, 0, 0) everywhere.
 *  3. Colour layers draw in definition order; a template layer (one with
 *     a local texture) contributes one instance per worn wearable of that
 *     texture's wearable type, in worn order (LLTexLayerTemplate::render).
 *     Bump-pass layers never enter the colour composite.
 *  4. The alpha finalisation (renderAlphaMaskTextures) runs last.
 *
 * One layer's draw (LLTexLayer::render):
 *  - Its net colour comes from findNetColor + calculateTexLayerColor
 *    (see [resolveNetColor]); a net alpha of ~0 skips the layer.
 *  - A layer with alpha params first builds its mask into the buffer's
 *    alpha channel (see [buildMask]), then draws with the blend
 *    (DEST_ALPHA, ONE_MINUS_DEST_ALPHA): out = src·M + dst·(1−M).
 *  - A layer with write_all_channels draws with BT_REPLACE instead.
 *  - Any other layer draws with BT_ALPHA: out = src·srcA + dst·(1−srcA),
 *    applied to all four channels (LLRender::blendFunc sets one factor
 *    pair for colour and alpha alike).
 *  - src is texel × net colour (the alpha-mask shader's
 *    `vertex_color * texture`); a fragment whose src alpha is below the
 *    pass minimum (0.004, or 0 for a write-all-channels texture draw) is
 *    discarded — not written at all. An unbound texture unit samples the
 *    renderer's white texture, so a colour-only layer fills with its net
 *    colour exactly.
 *
 * Precision: the engine accumulates in float, clamping each store to
 * [0, 1] the way an unorm target does, and quantises once at output
 * (round-to-nearest). The viewer's GL target quantises per draw; the
 * arithmetic structure — order, factors, masks, tints — is the source's.
 *
 * Out of scope, deliberately: the morph-mask geometry side channel
 * (renderMorphMasks' readback → applyMorphMask → dirtyMesh — AV-7's
 * apply path consumes gathered alpha; the masks' *pixel* role is fully
 * inside [buildMask]), bump/shine passes, and any upload.
 */
object BakeCompositor {
    /** F_APPROXIMATELY_ZERO (llmath.h): the viewer's approx-zero band. */
    private const val APPROX_ZERO = 0.00001f

    /** The alpha-mask shader's minimum alpha during colour draws. */
    private const val MIN_ALPHA = 0.004f

    private fun isApproxZero(f: Float) = f > -APPROX_ZERO && f < APPROX_ZERO

    /** Branchless [0, 1] clamp compiling to single-instruction min/max without JIT uncommon traps. */
    private fun clamp01(v: Float): Float = min(1f, max(0f, v))

    /**
     * The effective weight of a param for [avatarSex]: the current weight
     * when the sexes overlap, else the param's default (the
     * `(getSex() & getSex()) ? mCurWeight : getDefaultWeight()` test used
     * by both tex-layer param kinds).
     */
    fun effectiveWeight(
        avatarSex: AvatarSex,
        paramSex: AvatarSex,
        weight: Float,
        defaultWeight: Float,
    ): Float = if (avatarSex.matches(paramSex)) weight else defaultWeight

    /**
     * `LLTexLayerParamColor::getNetColor`: the ramp colour at [effWeight].
     * scaled = effWeight · (stops − 1); the colour lerps between the two
     * stops around it, and the last stop answers at/past the top. The stop
     * index is clamped into range — in-range weights (the viewer's domain)
     * are unaffected.
     */
    fun paramNetColor(
        colors: List<BakeColor4>,
        effWeight: Float,
    ): BakeColor4 {
        val last = colors.size - 1
        return if (last <= 0) {
            colors[0]
        } else {
            val scaled = effWeight * last
            val start = floor(scaled).toInt().coerceIn(0, last)
            if (start == last) {
                colors[last]
            } else {
                BakeColor4.lerp(colors[start], colors[start + 1], (scaled - start).coerceIn(0f, 1f))
            }
        }
    }

    /**
     * `LLTexLayer::calculateTexLayerColor`: fold each param's ramp colour
     * into [start] by its operation, then clamp. OP_BLEND lerps by the
     * param's raw current weight — not the sex-adjusted effective weight
     * its ramp colour used; that asymmetry is the source's.
     */
    fun calculateTexLayerColor(
        params: List<BakeParamColorDef>,
        weights: Map<Int, Float>,
        avatarSex: AvatarSex,
        start: BakeColor4,
    ): BakeColor4 {
        var net = start
        for (param in params) {
            val raw = weights[param.paramId] ?: param.defaultWeight
            val eff = effectiveWeight(avatarSex, param.sex, raw, param.defaultWeight)
            val paramNet = paramNetColor(param.colors, eff)
            net =
                when (param.operation) {
                    BakeColorOp.ADD -> net + paramNet
                    BakeColorOp.MULTIPLY -> net * paramNet
                    BakeColorOp.BLEND -> BakeColor4.lerp(net, paramNet, raw)
                }
        }
        return net.clamped()
    }

    /**
     * `LLTexGlobalColor::getColor` over the table's definitions: start at
     * (0,0,0,0) and fold the global colour's params; an empty definition
     * yields white. An unknown name yields the viewer's debug colour
     * (0, 1, 1, 1) from LLAvatarAppearance::getGlobalColor.
     */
    fun resolveGlobalColor(
        name: String,
        weights: Map<Int, Float>,
        avatarSex: AvatarSex,
    ): BakeColor4 {
        val defs = BakeTables.GLOBAL_COLORS[name]
        return when {
            defs == null -> BakeColor4(0f, 1f, 1f, 1f)
            defs.isEmpty() -> BakeColor4.WHITE
            else -> calculateTexLayerColor(defs, weights, avatarSex, BakeColor4.TRANSPARENT)
        }
    }

    /**
     * `LLTexLayer::findNetColor` + the fold: returns the net colour and
     * whether a colour was specified at all (false only for the default
     * opaque-white case, which draws no separate colour fill).
     * [globalColor] resolves a global colour name to its current value.
     */
    fun resolveNetColor(
        def: BakeLayerDef,
        weights: Map<Int, Float>,
        avatarSex: AvatarSex,
        globalColor: (String) -> BakeColor4,
    ): Pair<BakeColor4, Boolean> {
        if (def.paramColors.isNotEmpty()) {
            val start =
                when {
                    def.globalColor != null -> globalColor(def.globalColor)
                    def.fixedColor.a != 0f -> def.fixedColor
                    else -> BakeColor4.TRANSPARENT
                }
            return calculateTexLayerColor(def.paramColors, weights, avatarSex, start) to true
        }
        if (def.globalColor != null) return globalColor(def.globalColor) to true
        if (def.fixedColor.a != 0f) return def.fixedColor to true
        return BakeColor4.WHITE to false
    }

    /**
     * `LLImageTGA::decodeAndProcess` over a decoded single-component
     * gradient image: with domain > 0, out = clampb(255 · (v/255 · scale +
     * bias)) with scale = 1/domain, offset = (1 − domain) · clamp01(1 −
     * weight), bias = −scale · offset (clampb clamps to [0, 255] and the
     * byte cast truncates); with domain = 0, a step at threshold
     * (U8)(255 · clamp01(1 − weight)). Returns values in 0..1 at the
     * image's own resolution.
     */
    fun processAlphaGradient(
        image: BakeImage,
        domain: Float,
        weight: Float,
    ): FloatArray {
        require(image.components == 1) { "alpha gradient must be single-component, got ${image.components}" }
        val n = image.width * image.height
        val out = FloatArray(n)
        if (domain > 0f) {
            val scale = 1f / domain
            val offset = (1f - domain) * (1f - weight).coerceIn(0f, 1f)
            val bias = -(scale * offset)
            val lut = IntArray(256) { i -> (255f * (i / 255f * scale + bias)).coerceIn(0f, 255f).toInt() }
            for (i in 0 until n) out[i] = lut[image.data[i].toInt() and 0xFF] / 255f
        } else {
            val threshold = (255f * (1f - weight).coerceIn(0f, 1f)).toInt()
            for (i in 0 until n) out[i] = if ((image.data[i].toInt() and 0xFF) >= threshold) 1f else 0f
        }
        return out
    }

    /**
     * Composite one bake channel. [instances] is the channel's full ordered
     * instance list (mask instances included; see [expandChannel]).
     * [globalColors] carries caller-resolved global colours; a name absent
     * from it resolves from [BakeTables.GLOBAL_COLORS] over [globalWeights]
     * (the appearance-level weights, as the viewer's LLTexGlobalColor state
     * is appearance-level). [wornWearableTypes] is the set of WT_* ids
     * currently worn (the alpha-param skip rule reads it).
     */
    fun bakeChannel(
        setDef: BakeLayerSetDef,
        instances: List<BakeLayerInstance>,
        avatarSex: AvatarSex,
        globalColors: Map<String, BakeColor4> = emptyMap(),
        globalWeights: Map<Int, Float> = emptyMap(),
        wornWearableTypes: Set<Int> = emptySet(),
    ): BakeChannelResult {
        val w = setDef.width
        val h = setDef.height
        val buf = FloatArray(w * h * 4)
        val global: (String) -> BakeColor4 = { name ->
            globalColors[name] ?: resolveGlobalColor(name, globalWeights, avatarSex)
        }
        val maskInstances = instances.filter { it.def.visibilityMask }
        val visible = maskInstances.none { it.invisible }
        if (!visible) {
            // The set renders as a flat transparent fill (BT_REPLACE (0,0,0,0)).
            for (i in buf.indices) buf[i] = 0f
        } else {
            for (i in 0 until w * h) {
                buf[i * 4 + 3] = 1f
            }
            for (inst in instances) {
                if (inst.def.visibilityMask || inst.def.renderPass != BakeRenderPass.COLOR) continue
                renderLayer(inst, buf, w, h, avatarSex, global, wornWearableTypes)
            }
            finalAlpha(setDef, instances, maskInstances, buf, w, h)
        }
        val (slot, magic) = BakeTables.CHANNEL_CLAIMS[setDef.channel]
        return BakeChannelResult(setDef.channel, quantize(buf, w, h), visible, slot, magic)
    }

    /** One colour layer's draw: mask first (if any), then texture / static / fill. */
    private fun renderLayer(
        inst: BakeLayerInstance,
        buf: FloatArray,
        w: Int,
        h: Int,
        avatarSex: AvatarSex,
        global: (String) -> BakeColor4,
        wornWearableTypes: Set<Int>,
    ) {
        val def = inst.def
        val (netColor, colorSpecified) = resolveNetColor(def, inst.paramWeights, avatarSex, global)
        if (isApproxZero(netColor.a)) return

        val masked = def.paramAlphas.isNotEmpty()
        if (masked) buildMask(inst, netColor, buf, w, h, avatarSex, wornWearableTypes)
        val blend =
            when {
                def.writeAllChannels -> BakeBlendMode.REPLACE
                masked -> BakeBlendMode.MASKED
                else -> BakeBlendMode.ALPHA
            }

        if (def.localTexture >= 0 && !def.localTextureAlphaOnly) {
            val img = inst.image
            if (img != null) {
                BakeRasterOps.drawTextured(
                    buf,
                    w,
                    h,
                    img,
                    netColor,
                    blend,
                    if (def.writeAllChannels) 0f else MIN_ALPHA,
                )
            }
        }
        if (def.staticImageFile != null) {
            val img = inst.staticImage
            if (img != null) BakeRasterOps.drawTextured(buf, w, h, img, netColor, blend, MIN_ALPHA)
        }
        if ((def.localTexture < 0 || def.localTextureAlphaOnly) && def.staticImageFile == null && colorSpecified) {
            BakeRasterOps.drawFill(buf, w, h, netColor, blend)
        }
    }

    /**
     * renderMorphMasks' buffer effect: build this layer's mask in the
     * buffer's alpha channel. Unless the FIRST alpha param (list head,
     * skipped or not) is multiply-blend, the alpha starts cleared to 0.
     * Each param then accumulates — multiply-blend multiplies
     * (blendFunc DEST_ALPHA, ZERO: "approximates a min()"), the rest add
     * (BT_ADD: "approximates a max()") — with its processed gradient or its
     * flat effective weight. Afterwards the mask is multiplied by the
     * local texture's alpha (four-component textures only, per the source
     * check), by the static mask image's value when there is one, and by
     * the layer net colour's alpha when it is not ~1.
     */
    private fun buildMask(
        inst: BakeLayerInstance,
        netColor: BakeColor4,
        buf: FloatArray,
        w: Int,
        h: Int,
        avatarSex: AvatarSex,
        wornWearableTypes: Set<Int>,
    ) {
        val def = inst.def
        val params = def.paramAlphas
        if (!params.first().multiplyBlend) {
            for (i in 0 until w * h) buf[i * 4 + 3] = 0f
        }
        for (param in params) {
            val raw = inst.paramWeights[param.paramId] ?: param.defaultWeight
            val eff = effectiveWeight(avatarSex, param.sex, raw, param.defaultWeight)
            if (param.skipIfZeroWeight && isApproxZero(eff)) continue
            if (param.wearableType != -1 && param.wearableType !in wornWearableTypes) continue
            val gradImg = param.staticImageFile?.let { inst.alphaImages[param.paramId] }
            if (param.staticImageFile != null && gradImg == null) {
                // The gradient failed to load: the param contributes
                // nothing (the viewer's forced render carries on).
                continue
            }
            if (gradImg == null) {
                BakeRasterOps.applyFlatAlphaParam(buf, w * h, eff, param.multiplyBlend)
            } else {
                val field = processAlphaGradient(gradImg, param.domain, eff)
                BakeRasterOps.applyGradientField(buf, w, h, field, gradImg.width, gradImg.height, param.multiplyBlend)
            }
        }
        val img = inst.image
        if (def.localTexture >= 0 && img != null && img.components == 4) {
            BakeRasterOps.multiplyComponentMask(buf, w, h, img, 3)
        }
        val simg = inst.staticImage
        if (def.staticImageFile != null &&
            def.staticImageIsMask &&
            simg != null &&
            (simg.components == 4 || simg.components == 1)
        ) {
            BakeRasterOps.multiplyMaskImage(buf, w, h, simg)
        }
        if (abs(netColor.a - 1f) >= APPROX_ZERO) {
            val na = netColor.a
            for (i in 0 until w * h) {
                val ai = i * 4 + 3
                buf[ai] = clamp01(buf[ai] * na)
            }
        }
    }

    /**
     * renderAlphaMaskTextures: alpha channel only. A static alpha image
     * replaces the alpha (BT_REPLACE, subject to the 0.004 discard);
     * otherwise, when the set clears alpha or has mask layers, the alpha
     * is set to 1. Then every mask instance multiplies the alpha by its
     * texture's mask value (BT_MULT_ALPHA via blendAlphaTexture: the
     * static image when the layer names one, else its local texture).
     */
    private fun finalAlpha(
        setDef: BakeLayerSetDef,
        instances: List<BakeLayerInstance>,
        maskInstances: List<BakeLayerInstance>,
        buf: FloatArray,
        w: Int,
        h: Int,
    ) {
        if (setDef.staticAlphaFile != null) {
            val resolved = staticAlphaImage(setDef, instances)
            if (resolved != null) {
                BakeRasterOps.replaceStaticAlpha(buf, w, h, resolved, MIN_ALPHA)
            }
        } else if (setDef.clearAlpha || maskInstances.isNotEmpty()) {
            for (i in 0 until w * h) buf[i * 4 + 3] = 1f
        }
        for (inst in maskInstances) {
            val img = if (inst.def.staticImageFile != null) inst.staticImage else inst.image
            if (img == null) continue
            BakeRasterOps.multiplyMaskImage(buf, w, h, img)
        }
    }

    /**
     * The set-level static alpha image travels on the channel's instances:
     * the first instance whose layer names the set's alpha file as its
     * static image supplies it. No layer set in the current LAD names a
     * static alpha file, so this is dormant in practice.
     */
    private fun staticAlphaImage(
        setDef: BakeLayerSetDef,
        instances: List<BakeLayerInstance>,
    ): BakeImage? =
        instances
            .firstOrNull { it.staticImage != null && it.def.staticImageFile == setDef.staticAlphaFile }
            ?.staticImage

    private fun quantize(
        buf: FloatArray,
        w: Int,
        h: Int,
    ): BakeImage {
        val out = ByteArray(w * h * 4)
        for (i in buf.indices) {
            out[i] = (clamp01(buf[i]) * 255f + 0.5f).toInt().toByte()
        }
        return BakeImage.rgba(w, h, out)
    }

    /**
     * Expand a layer set's definitions into the ordered instance list
     * [bakeChannel] consumes, resolving everything through [resolver]:
     * template layers (local texture present) expand to one instance per
     * worn wearable of that texture's wearable type, in worn order; fixed
     * layers expand to a single instance (index 0).
     */
    fun expandChannel(
        setDef: BakeLayerSetDef,
        resolver: BakeResolver,
    ): List<BakeLayerInstance> {
        val out = ArrayList<BakeLayerInstance>()
        for (def in setDef.layers) {
            val count =
                if (def.localTexture >= 0) {
                    resolver.wornCount(BakeTables.TEXTURE_WEARABLE_TYPES[def.localTexture])
                } else {
                    1
                }
            for (i in 0 until count) {
                out += buildLayerInstance(def, resolver, i)
            }
        }
        return out
    }

    private fun buildLayerInstance(
        def: BakeLayerDef,
        resolver: BakeResolver,
        index: Int,
    ): BakeLayerInstance {
        val weights = HashMap<Int, Float>()
        for (p in def.paramColors) weights[p.paramId] = resolver.paramWeight(p.paramId, index)
        for (p in def.paramAlphas) weights[p.paramId] = resolver.paramWeight(p.paramId, index)
        val alphaImages = HashMap<Int, BakeImage>()
        for (p in def.paramAlphas) {
            val file = p.staticImageFile ?: continue
            resolver.staticImage(file)?.let { alphaImages[p.paramId] = it }
        }
        return BakeLayerInstance(
            def = def,
            image = if (def.localTexture >= 0) resolver.localImage(def.localTexture, index) else null,
            staticImage = def.staticImageFile?.let { resolver.staticImage(it) },
            alphaImages = alphaImages,
            paramWeights = weights,
            invisible = def.localTexture >= 0 && resolver.invisible(def.localTexture, index),
        )
    }

    /** Bake all eleven channels from the table's layer sets. */
    fun bakeAll(input: BakeAvatarInput): List<BakeChannelResult> =
        BakeTables.LAYER_SETS.map { def ->
            bakeChannel(
                def,
                input.channels[def.channel] ?: emptyList(),
                input.sex,
                input.globalColors,
                input.globalWeights,
                input.wornWearableTypes,
            )
        }
}

/**
 * Caller-supplied resolution for [BakeCompositor.expandChannel]: worn
 * counts by wearable type, decoded images by texture slot / static file
 * key, current param weights, and the IMG_INVISIBLE test — instance index
 * is the worn order position for template layers, 0 for fixed layers.
 */
class BakeResolver(
    val wornCount: (wearableType: Int) -> Int,
    val localImage: (textureIndex: Int, instance: Int) -> BakeImage?,
    val staticImage: (fileName: String) -> BakeImage?,
    val paramWeight: (paramId: Int, instance: Int) -> Float,
    val invisible: (textureIndex: Int, instance: Int) -> Boolean,
)

/** Everything [BakeCompositor.bakeAll] needs for one avatar. */
class BakeAvatarInput(
    val sex: AvatarSex,
    val wornWearableTypes: Set<Int> = emptySet(),
    val globalColors: Map<String, BakeColor4> = emptyMap(),
    val globalWeights: Map<Int, Float> = emptyMap(),
    val channels: Map<Int, List<BakeLayerInstance>> = emptyMap(),
)
