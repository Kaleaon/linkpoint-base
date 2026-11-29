package app.linkpoint.core

import app.linkpoint.core.scene.AvatarSex
import app.linkpoint.core.scene.BakeAvatarInput
import app.linkpoint.core.scene.BakeColor4
import app.linkpoint.core.scene.BakeColorOp
import app.linkpoint.core.scene.BakeCompositor
import app.linkpoint.core.scene.BakeImage
import app.linkpoint.core.scene.BakeLayerDef
import app.linkpoint.core.scene.BakeLayerInstance
import app.linkpoint.core.scene.BakeLayerSetDef
import app.linkpoint.core.scene.BakeParamAlphaDef
import app.linkpoint.core.scene.BakeParamColorDef
import app.linkpoint.core.scene.BakeRenderPass
import app.linkpoint.core.scene.BakeResolver
import app.linkpoint.core.scene.BakeTables
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AV-8 core side (design §14 U-12): the local baker's vectors. Every
 * expected value is hand-derived from the official viewer's tex-layer
 * sources at the avatar-kit pin (cc3888cf) — lltexlayer.cpp,
 * lltexlayerparams.cpp, lltexglobalcolor.cpp, llrender.cpp's blend table,
 * alphamaskF.glsl's discard, llimagetga.cpp's decodeAndProcess — per the
 * rule citations in BakeCompositor's doc.
 */
class BakeCompositorTest {

    private fun px(img: BakeImage, x: Int, y: Int): List<Int> {
        val i = (y * img.width + x) * 4
        return listOf(
            img.data[i].toInt() and 0xFF, img.data[i + 1].toInt() and 0xFF,
            img.data[i + 2].toInt() and 0xFF, img.data[i + 3].toInt() and 0xFF,
        )
    }

    private fun rgbaImg(r: Int, g: Int, b: Int, a: Int) =
        BakeImage(1, 1, 4, byteArrayOf(r.toByte(), g.toByte(), b.toByte(), a.toByte()))

    private fun setDef(
        w: Int = 2, h: Int = 2, clearAlpha: Boolean = true,
        staticAlphaFile: String? = null, layers: List<BakeLayerDef>,
    ) = BakeLayerSetDef(0, "head", w, h, clearAlpha, staticAlphaFile, layers)

    private fun bake(
        set: BakeLayerSetDef,
        instances: List<BakeLayerInstance>,
        worn: Set<Int> = emptySet(),
    ) = BakeCompositor.bakeChannel(set, instances, AvatarSex.BOTH, wornWearableTypes = worn)

    // ---------- plain draws (BT_ALPHA / fill / discard) ----------

    @Test
    fun solidColourFillCoversChannel() {
        val layer = BakeLayerDef("fill", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val out = bake(setDef(layers = listOf(layer)), listOf(BakeLayerInstance(layer)))
        assertEquals(listOf(255, 0, 0, 255), px(out.image, 0, 0))
        assertEquals(listOf(255, 0, 0, 255), px(out.image, 1, 1))
        assertTrue(out.visible)
    }

    @Test
    fun halfAlphaFillBlendsOverPreviousLayer() {
        val red = BakeLayerDef("red", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val blue = BakeLayerDef("blue", BakeRenderPass.COLOR, fixedColor = BakeColor4(0f, 0f, 1f, 0.5f))
        val out = bake(setDef(layers = listOf(red, blue)), listOf(BakeLayerInstance(red), BakeLayerInstance(blue)))
        // BT_ALPHA: rgb = (0*.5+1*.5, 0, 1*.5+0*.5); alpha forced to 1 by clearAlpha.
        assertEquals(listOf(128, 0, 128, 255), px(out.image, 0, 0))
    }

    @Test
    fun clearAlphaFalseKeepsDrawnAlpha() {
        val red = BakeLayerDef("red", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val blue = BakeLayerDef("blue", BakeRenderPass.COLOR, fixedColor = BakeColor4(0f, 0f, 1f, 0.5f))
        val out = bake(
            setDef(clearAlpha = false, layers = listOf(red, blue)),
            listOf(BakeLayerInstance(red), BakeLayerInstance(blue)),
        )
        // alpha = .5*.5 + 1*.5 = .75 -> 191; no final-alpha phase touches it.
        assertEquals(listOf(128, 0, 128, 191), px(out.image, 0, 0))
    }

    @Test
    fun layerOrderIsDefinitionOrder() {
        val red = BakeLayerDef("red", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val blue = BakeLayerDef("blue", BakeRenderPass.COLOR, fixedColor = BakeColor4(0f, 0f, 1f, 1f))
        val out = bake(setDef(layers = listOf(red, blue)), listOf(BakeLayerInstance(red), BakeLayerInstance(blue)))
        assertEquals(listOf(0, 0, 255, 255), px(out.image, 0, 0))
    }

    @Test
    fun bumpLayersNeverEnterTheColourComposite() {
        val bump = BakeLayerDef("bump", BakeRenderPass.BUMP, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val out = bake(setDef(layers = listOf(bump)), listOf(BakeLayerInstance(bump)))
        assertEquals(listOf(0, 0, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun approxZeroNetAlphaSkipsTheLayer() {
        val ghost = BakeLayerDef("ghost", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 0.000001f))
        val out = bake(setDef(layers = listOf(ghost)), listOf(BakeLayerInstance(ghost)))
        assertEquals(listOf(0, 0, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun textureIsTintedByNetColour() {
        val layer = BakeLayerDef(
            "tex", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f), localTexture = 4,
        )
        val inst = BakeLayerInstance(layer, image = rgbaImg(128, 128, 128, 255))
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        // src = texel x tint = (128/255, 0, 0, 1), drawn opaque.
        assertEquals(listOf(128, 0, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun fragmentBelowMinimumAlphaIsDiscarded() {
        val layer = BakeLayerDef("tex", BakeRenderPass.COLOR, localTexture = 4)
        val inst = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 1)) // alpha 1/255 < 0.004
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        assertEquals(listOf(0, 0, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun bilinearSamplingUsesTexelCentres() {
        val img = BakeImage(2, 1, 4, byteArrayOf(0, 0, 0, 255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()))
        val layer = BakeLayerDef("tex", BakeRenderPass.COLOR, localTexture = 0)
        val out = bake(setDef(w = 4, h = 1, layers = listOf(layer)), listOf(BakeLayerInstance(layer, image = img)))
        // u centres .125/.375/.625/.875 -> texel space -.25/.25/.75/1.25 -> 0, .25, .75, 1.
        assertEquals(listOf(0, 0, 0, 255), px(out.image, 0, 0))
        assertEquals(listOf(64, 64, 64, 255), px(out.image, 1, 0))
        assertEquals(listOf(191, 191, 191, 255), px(out.image, 2, 0))
        assertEquals(listOf(255, 255, 255, 255), px(out.image, 3, 0))
    }

    // ---------- write_all_channels (BT_REPLACE) ----------

    @Test
    fun writeAllChannelsReplacesAndIgnoresMinimumAlpha() {
        val red = BakeLayerDef("red", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        val rep = BakeLayerDef("rep", BakeRenderPass.COLOR, writeAllChannels = true, localTexture = 5)
        val faint = BakeLayerDef("faint", BakeRenderPass.COLOR, writeAllChannels = true, localTexture = 5)
        val out = bake(
            setDef(clearAlpha = false, layers = listOf(red, rep, faint)),
            listOf(
                BakeLayerInstance(red),
                BakeLayerInstance(rep, image = rgbaImg(0, 0, 255, 64)),
                BakeLayerInstance(faint, image = rgbaImg(10, 20, 30, 1)),
            ),
        )
        // REPLACE writes src verbatim, and the write-all draw's minimum
        // alpha is 0, so even alpha 1/255 lands.
        assertEquals(listOf(10, 20, 30, 1), px(out.image, 0, 0))
    }

    // ---------- alpha masks ----------

    private fun alphaParam(
        id: Int, multiply: Boolean = false, skipZero: Boolean = false, type: Int = -1, domain: Float = 0f,
    ) = BakeParamAlphaDef(id, null, multiply, skipZero, domain, AvatarSex.BOTH, 0f, type)

    private fun maskedLayer(param: BakeParamAlphaDef, tint: BakeColor4 = BakeColor4(0f, 1f, 0f, 1f)) =
        BakeLayerDef("masked", BakeRenderPass.COLOR, fixedColor = tint, localTexture = 4, paramAlphas = listOf(param))

    @Test
    fun maskedLayerBlendsByDestinationAlpha() {
        val layer = maskedLayer(alphaParam(1))
        val inst = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 0.5f))
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        // Mask: first param is add -> clear to 0, then +0.5. Draw:
        // out = src*M + dst*(1-M) = (0,1,0,1)*.5 + (0,0,0,.5)*.5 -> g .5.
        assertEquals(listOf(0, 128, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun multiplyMaskParamsApproximateMin() {
        val layer = BakeLayerDef(
            "masked", BakeRenderPass.COLOR, localTexture = 4,
            paramAlphas = listOf(alphaParam(1, multiply = true), alphaParam(2, multiply = true)),
        )
        val inst = BakeLayerInstance(
            layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 0.8f, 2 to 0.5f),
        )
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        // First param multiply -> no clear; mask = 1 * .8 * .5 = .4 -> 102.
        assertEquals(listOf(102, 102, 102, 255), px(out.image, 0, 0))
    }

    @Test
    fun addMaskParamsAccumulateAndClamp() {
        val layer = BakeLayerDef(
            "masked", BakeRenderPass.COLOR, localTexture = 4,
            paramAlphas = listOf(alphaParam(1), alphaParam(2)),
        )
        val inst = BakeLayerInstance(
            layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 0.7f, 2 to 0.7f),
        )
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        assertEquals(listOf(255, 255, 255, 255), px(out.image, 0, 0))
    }

    @Test
    fun maskMultipliedByTextureAlphaOnlyForFourComponents() {
        val layer = maskedLayer(alphaParam(1), tint = BakeColor4.WHITE)
        val four = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 128), paramWeights = mapOf(1 to 1f))
        val outFour = bake(setDef(layers = listOf(layer)), listOf(four))
        // Mask 1.0 x texture alpha 128/255 -> draw factor ~.502 -> 128.
        assertEquals(listOf(128, 128, 128, 255), px(outFour.image, 0, 0))

        val three = BakeLayerInstance(
            layer, image = BakeImage(1, 1, 3, byteArrayOf(255.toByte(), 255.toByte(), 255.toByte())),
            paramWeights = mapOf(1 to 1f),
        )
        val outThree = bake(setDef(layers = listOf(layer)), listOf(three))
        assertEquals(listOf(255, 255, 255, 255), px(outThree.image, 0, 0))
    }

    @Test
    fun netColourAlphaMultipliesTheMask() {
        val layer = maskedLayer(alphaParam(1), tint = BakeColor4(1f, 1f, 1f, 0.5f))
        val inst = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 1f))
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        // Mask 1.0 x net alpha .5 -> .5; rgb = 1*.5 -> 128.
        assertEquals(listOf(128, 128, 128, 255), px(out.image, 0, 0))
    }

    @Test
    fun skipIfZeroWeightStillClearsButContributesNothing() {
        val layer = maskedLayer(alphaParam(1, skipZero = true))
        val inst = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 0f))
        val out = bake(setDef(layers = listOf(layer)), listOf(inst))
        assertEquals(listOf(0, 0, 0, 255), px(out.image, 0, 0))
    }

    @Test
    fun alphaParamSkippedWhenItsWearableTypeIsNotWorn() {
        val layer = maskedLayer(alphaParam(1, type = 14)) // WT_TATTOO
        val inst = BakeLayerInstance(layer, image = rgbaImg(255, 255, 255, 255), paramWeights = mapOf(1 to 1f))
        val notWorn = bake(setDef(layers = listOf(layer)), listOf(inst), worn = emptySet())
        assertEquals(listOf(0, 0, 0, 255), px(notWorn.image, 0, 0))
        val worn = bake(setDef(layers = listOf(layer)), listOf(inst), worn = setOf(14))
        assertEquals(listOf(0, 255, 0, 255), px(worn.image, 0, 0))
    }

    // ---------- visibility masks / final alpha ----------

    private fun maskSetUp(): Pair<BakeLayerSetDef, List<BakeLayerInstance>> {
        val fill = BakeLayerDef("fill", BakeRenderPass.COLOR, fixedColor = BakeColor4.WHITE)
        val mask = BakeLayerDef("mask", BakeRenderPass.COLOR, visibilityMask = true, localTexture = 21)
        val set = setDef(clearAlpha = false, layers = listOf(fill, mask))
        return set to listOf(
            BakeLayerInstance(fill),
            BakeLayerInstance(mask, image = rgbaImg(255, 255, 255, 128)),
        )
    }

    @Test
    fun visibilityMaskMultipliesFinalAlpha() {
        val (set, instances) = maskSetUp()
        val out = bake(set, instances)
        // Mask layers present -> alpha first set to 1, then x 128/255.
        assertEquals(listOf(255, 255, 255, 128), px(out.image, 0, 0))
        assertTrue(out.visible)
    }

    @Test
    fun invisibleMaskInstanceMakesWholeSetInvisible() {
        val (set, instances) = maskSetUp()
        val hidden = instances.mapIndexed { i, inst ->
            if (i == 1) BakeLayerInstance(inst.def, image = inst.image, invisible = true) else inst
        }
        val out = bake(set, hidden)
        assertFalse(out.visible)
        assertEquals(listOf(0, 0, 0, 0), px(out.image, 0, 0))
    }

    @Test
    fun staticAlphaFileReplacesFinalAlpha() {
        val carrier = BakeLayerDef("carrier", BakeRenderPass.COLOR, staticImageFile = "set_alpha.tga")
        val set = setDef(staticAlphaFile = "set_alpha.tga", layers = listOf(carrier))
        val grey = BakeImage(1, 1, 1, byteArrayOf(64))
        val out = bake(set, listOf(BakeLayerInstance(carrier, staticImage = grey)))
        // The carrier draws its 1-comp static as (64/255 grey, opaque);
        // the set's static alpha then replaces alpha with 64/255.
        assertEquals(listOf(64, 64, 64, 64), px(out.image, 0, 0))
    }

    // ---------- colour params / net colour ----------

    private fun colorParam(
        id: Int, op: BakeColorOp, colors: List<BakeColor4>,
        sex: AvatarSex = AvatarSex.BOTH, default: Float = 0f,
    ) = BakeParamColorDef(id, op, colors, sex, default, -1)

    @Test
    fun rampInterpolatesBetweenStops() {
        val ramp = listOf(BakeColor4(0f, 0f, 0f, 0f), BakeColor4(1f, 1f, 1f, 1f))
        assertEquals(BakeColor4(0.5f, 0.5f, 0.5f, 0.5f), BakeCompositor.paramNetColor(ramp, 0.5f))
        assertEquals(BakeColor4(1f, 1f, 1f, 1f), BakeCompositor.paramNetColor(ramp, 1f))
        assertEquals(BakeColor4(0f, 0f, 0f, 0f), BakeCompositor.paramNetColor(ramp, 0f))
        val three = listOf(BakeColor4(0f, 0f, 0f, 1f), BakeColor4(0.5f, 0.5f, 0.5f, 1f), BakeColor4.WHITE)
        assertEquals(BakeColor4(0.75f, 0.75f, 0.75f, 1f), BakeCompositor.paramNetColor(three, 0.75f))
    }

    @Test
    fun colourOperationsFoldInOrder() {
        val add = BakeCompositor.calculateTexLayerColor(
            listOf(colorParam(1, BakeColorOp.ADD, listOf(BakeColor4(1f, 0f, 0f, 1f)))),
            mapOf(1 to 1f), AvatarSex.BOTH, BakeColor4.TRANSPARENT,
        )
        assertEquals(BakeColor4(1f, 0f, 0f, 1f), add)
        val mul = BakeCompositor.calculateTexLayerColor(
            listOf(colorParam(1, BakeColorOp.MULTIPLY, listOf(BakeColor4(0.5f, 1f, 1f, 1f)))),
            mapOf(1 to 1f), AvatarSex.BOTH, BakeColor4.WHITE,
        )
        assertEquals(BakeColor4(0.5f, 1f, 1f, 1f), mul)
    }

    @Test
    fun blendOperationUsesRawWeightNotEffectiveWeight() {
        // Sex mismatch: the ramp reads the default (0 -> single stop is the
        // same colour), but OP_BLEND's factor is the raw current weight.
        val param = BakeParamColorDef(
            7, BakeColorOp.BLEND, listOf(BakeColor4.WHITE), AvatarSex.FEMALE, 0f, -1,
        )
        val net = BakeCompositor.calculateTexLayerColor(
            listOf(param), mapOf(7 to 0.25f), AvatarSex.MALE, BakeColor4.TRANSPARENT,
        )
        assertEquals(BakeColor4(0.25f, 0.25f, 0.25f, 0.25f), net)
    }

    @Test
    fun sexMismatchFallsBackToDefaultWeight() {
        assertEquals(
            0.3f,
            BakeCompositor.effectiveWeight(AvatarSex.MALE, AvatarSex.FEMALE, 0.9f, 0.3f), 0f,
        )
        assertEquals(
            0.9f,
            BakeCompositor.effectiveWeight(AvatarSex.FEMALE, AvatarSex.FEMALE, 0.9f, 0.3f), 0f,
        )
        assertEquals(
            0.9f,
            BakeCompositor.effectiveWeight(AvatarSex.MALE, AvatarSex.BOTH, 0.9f, 0.3f), 0f,
        )
    }

    @Test
    fun netColorPrecedence() {
        val global: (String) -> BakeColor4 = { BakeColor4(0.2f, 0.2f, 0.2f, 1f) }
        val withParams = BakeLayerDef(
            "l", BakeRenderPass.COLOR, globalColor = "skin_color",
            fixedColor = BakeColor4(1f, 0f, 0f, 1f),
            paramColors = listOf(colorParam(1, BakeColorOp.MULTIPLY, listOf(BakeColor4.WHITE))),
        )
        // Params present: start from the global colour, multiply by white.
        assertEquals(
            BakeColor4(0.2f, 0.2f, 0.2f, 1f) to true,
            BakeCompositor.resolveNetColor(withParams, mapOf(1 to 1f), AvatarSex.BOTH, global),
        )
        val fixedOnly = BakeLayerDef("l", BakeRenderPass.COLOR, fixedColor = BakeColor4(1f, 0f, 0f, 1f))
        assertEquals(
            BakeColor4(1f, 0f, 0f, 1f) to true,
            BakeCompositor.resolveNetColor(fixedOnly, emptyMap(), AvatarSex.BOTH, global),
        )
        val bare = BakeLayerDef("l", BakeRenderPass.COLOR)
        assertEquals(
            BakeColor4.WHITE to false,
            BakeCompositor.resolveNetColor(bare, emptyMap(), AvatarSex.BOTH, global),
        )
    }

    @Test
    fun globalColoursResolveFromTables() {
        // Unknown name -> the viewer's debug cyan.
        assertEquals(
            BakeColor4(0f, 1f, 1f, 1f),
            BakeCompositor.resolveGlobalColor("no_such_colour", emptyMap(), AvatarSex.BOTH),
        )
        // skin_color at defaults: param 111 ramp at .5 -> lerp of stops 1,2;
        // param 110 blends by 0 (no-op); param 108 adds stop 0 (0,0,0,1),
        // pushing alpha to 2 -> clamped to 1.
        val skin = BakeCompositor.resolveGlobalColor("skin_color", emptyMap(), AvatarSex.BOTH)
        assertEquals(0.64706f, skin.r, 1e-4f)
        assertEquals(0.42549f, skin.g, 1e-4f)
        assertEquals(0.25098f, skin.b, 1e-4f)
        assertEquals(1f, skin.a, 1e-4f)
    }

    // ---------- alpha gradient processing (decodeAndProcess) ----------

    @Test
    fun gradientLutMatchesDecodeAndProcess() {
        val img = BakeImage(4, 1, 1, byteArrayOf(0, 64, 128.toByte(), 255.toByte()))
        val out = BakeCompositor.processAlphaGradient(img, domain = 0.5f, weight = 0.5f)
        // scale 2, offset .25, bias -.5: lut = clampb(2i - 127.5) truncated.
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[1], 0f) // 0.5 truncates to 0
        assertEquals(128f / 255f, out[2], 0f)
        assertEquals(1f, out[3], 0f)
    }

    @Test
    fun gradientThresholdBranch() {
        val img = BakeImage(3, 1, 1, byteArrayOf(126, 127, 200.toByte()))
        val out = BakeCompositor.processAlphaGradient(img, domain = 0f, weight = 0.5f)
        // threshold = (U8)(255 * .5) = 127.
        assertEquals(0f, out[0], 0f)
        assertEquals(1f, out[1], 0f)
        assertEquals(1f, out[2], 0f)
    }

    // ---------- image model ----------

    @Test
    fun imageComponentExpansionAndMaskReads() {
        val one = BakeImage(1, 1, 1, byteArrayOf(200.toByte()))
        assertEquals(BakeColor4(200f / 255f, 200f / 255f, 200f / 255f, 1f), one.colorAt(0, 0))
        assertEquals(200f / 255f, one.maskAt(0, 0), 0f)
        val two = BakeImage(1, 1, 2, byteArrayOf(100, 50))
        assertEquals(BakeColor4(100f / 255f, 100f / 255f, 100f / 255f, 50f / 255f), two.colorAt(0, 0))
        assertEquals(50f / 255f, two.maskAt(0, 0), 0f)
        val three = BakeImage(1, 1, 3, byteArrayOf(10, 20, 30))
        assertEquals(1f, three.maskAt(0, 0), 0f)
    }

    // ---------- stack building / bakeAll ----------

    @Test
    fun templateLayersExpandPerWornWearable() {
        val skin = BakeLayerDef("skin", BakeRenderPass.COLOR, localTexture = 0) // TEX_HEAD_BODYPAINT -> WT_SKIN
        val fixed = BakeLayerDef("fixed", BakeRenderPass.COLOR)
        val mask = BakeLayerDef("mask", BakeRenderPass.COLOR, visibilityMask = true, localTexture = 21) // WT_ALPHA
        val set = BakeLayerSetDef(0, "head", 2, 2, layers = listOf(skin, fixed, mask))
        val resolver = BakeResolver(
            wornCount = { wt -> when (wt) { 1 -> 2; 13 -> 1; else -> 0 } },
            localImage = { _, _ -> rgbaImg(255, 255, 255, 255) },
            staticImage = { null },
            paramWeight = { _, _ -> 0.5f },
            invisible = { _, instance -> instance == 1 },
        )
        val instances = BakeCompositor.expandChannel(set, resolver)
        assertEquals(4, instances.size)
        assertTrue(instances[0].def === skin && !instances[0].invisible)
        assertTrue(instances[1].def === skin && instances[1].invisible)
        assertTrue(instances[2].def === fixed)
        assertTrue(instances[3].def === mask)
    }

    @Test
    fun bakeAllClaimsAllElevenChannels() {
        val results = BakeCompositor.bakeAll(BakeAvatarInput(AvatarSex.BOTH))
        assertEquals(11, results.size)
        for ((i, r) in results.withIndex()) {
            assertEquals(i, r.channel)
            assertEquals(BakeTables.CHANNEL_CLAIMS[i].first, r.textureIndex)
            assertEquals(BakeTables.CHANNEL_CLAIMS[i].second, r.magicId)
            assertTrue(r.visible)
            assertEquals(listOf(0, 0, 0, 255), px(r.image, 0, 0))
        }
        assertEquals(2048, results[0].image.width)
        assertEquals(512, results[3].image.width) // eyes
    }
}
