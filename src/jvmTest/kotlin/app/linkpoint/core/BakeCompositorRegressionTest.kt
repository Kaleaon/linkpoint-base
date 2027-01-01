package app.linkpoint.core

import app.linkpoint.core.scene.AvatarSex
import app.linkpoint.core.scene.BakeColor4
import app.linkpoint.core.scene.BakeCompositor
import app.linkpoint.core.scene.BakeImage
import app.linkpoint.core.scene.BakeLayerDef
import app.linkpoint.core.scene.BakeLayerInstance
import app.linkpoint.core.scene.BakeLayerSetDef
import app.linkpoint.core.scene.BakeParamAlphaDef
import app.linkpoint.core.scene.BakeRenderPass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.floor

/**
 * Reference-parity and allocation regression tests for the fused primitive sampling,
 * row hoisting, horizontal LUT, and 1:1 fast paths in [BakeImage] and [BakeCompositor].
 */
class BakeCompositorRegressionTest {
    private fun setDef(
        w: Int,
        h: Int,
        clearAlpha: Boolean = true,
        staticAlphaFile: String? = null,
        layers: List<BakeLayerDef>,
    ) = BakeLayerSetDef(0, "head", w, h, clearAlpha, staticAlphaFile, layers)

    private fun bake(
        set: BakeLayerSetDef,
        instances: List<BakeLayerInstance>,
    ) = BakeCompositor.bakeChannel(set, instances, AvatarSex.BOTH)

    private fun deterministicImage(
        w: Int,
        h: Int,
        comps: Int,
        seed: Int,
    ): BakeImage {
        val data = ByteArray(w * h * comps)
        var s = seed
        for (i in data.indices) {
            s = s * 1664525 + 1013904223
            data[i] = ((s ushr 24) and 0xFF).toByte()
        }
        if (comps == 2 || comps == 4) {
            val aOff = comps - 1
            if (w * h >= 4) {
                data[aOff] = 0
                data[comps + aOff] = 1
                data[2 * comps + aOff] = 2
                data[3 * comps + aOff] = 255.toByte()
            }
        }
        return BakeImage(w, h, comps, data)
    }

    private fun refCompAt(
        img: BakeImage,
        x: Int,
        y: Int,
        c: Int,
    ): Float {
        val cx = x.coerceIn(0, img.width - 1)
        val cy = y.coerceIn(0, img.height - 1)
        return (img.data[(cy * img.width + cx) * img.components + c].toInt() and 0xFF) / 255f
    }

    private fun refSampleComp(
        img: BakeImage,
        c: Int,
        u: Float,
        v: Float,
    ): Float {
        val fx = u * img.width - 0.5f
        val fy = v * img.height - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val lo = refCompAt(img, x0, y0, c) * (1f - tx) + refCompAt(img, x0 + 1, y0, c) * tx
        val hi = refCompAt(img, x0, y0 + 1, c) * (1f - tx) + refCompAt(img, x0 + 1, y0 + 1, c) * tx
        return lo * (1f - ty) + hi * ty
    }

    private fun refSampleColor(
        img: BakeImage,
        u: Float,
        v: Float,
    ): BakeColor4 =
        when (img.components) {
            1 -> refSampleComp(img, 0, u, v).let { BakeColor4(it, it, it, 1f) }
            2 ->
                BakeColor4(
                    refSampleComp(img, 0, u, v),
                    refSampleComp(img, 0, u, v),
                    refSampleComp(img, 0, u, v),
                    refSampleComp(img, 1, u, v),
                )
            3 ->
                BakeColor4(
                    refSampleComp(img, 0, u, v),
                    refSampleComp(img, 1, u, v),
                    refSampleComp(img, 2, u, v),
                    1f,
                )
            else ->
                BakeColor4(
                    refSampleComp(img, 0, u, v),
                    refSampleComp(img, 1, u, v),
                    refSampleComp(img, 2, u, v),
                    refSampleComp(img, 3, u, v),
                )
        }

    private fun refSampleMask(
        img: BakeImage,
        u: Float,
        v: Float,
    ): Float =
        when (img.components) {
            1 -> refSampleComp(img, 0, u, v)
            3 -> 1f
            else -> refSampleComp(img, img.components - 1, u, v)
        }

    private fun refSampleField(
        field: FloatArray,
        fw: Int,
        fh: Int,
        u: Float,
        v: Float,
    ): Float {
        fun at(
            x: Int,
            y: Int,
        ) = field[y.coerceIn(0, fh - 1) * fw + x.coerceIn(0, fw - 1)]
        val fx = u * fw - 0.5f
        val fy = v * fh - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val lo = at(x0, y0) * (1f - tx) + at(x0 + 1, y0) * tx
        val hi = at(x0, y0 + 1) * (1f - tx) + at(x0 + 1, y0 + 1) * tx
        return lo * (1f - ty) + hi * ty
    }

    private fun refQuantize(buf: FloatArray): ByteArray =
        ByteArray(buf.size) { i ->
            (buf[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }

    private fun refBlendPixel(
        buf: FloatArray,
        di: Int,
        src: BakeColor4,
        mode: String,
    ) {
        when (mode) {
            "REPLACE" -> {
                buf[di] = src.r
                buf[di + 1] = src.g
                buf[di + 2] = src.b
                buf[di + 3] = src.a
            }
            "ALPHA" -> {
                val s = src.a
                val d = 1f - s
                buf[di] = (src.r * s + buf[di] * d).coerceIn(0f, 1f)
                buf[di + 1] = (src.g * s + buf[di + 1] * d).coerceIn(0f, 1f)
                buf[di + 2] = (src.b * s + buf[di + 2] * d).coerceIn(0f, 1f)
                buf[di + 3] = (src.a * s + buf[di + 3] * d).coerceIn(0f, 1f)
            }
            else -> {
                val s = buf[di + 3]
                val d = 1f - s
                buf[di] = (src.r * s + buf[di] * d).coerceIn(0f, 1f)
                buf[di + 1] = (src.g * s + buf[di + 1] * d).coerceIn(0f, 1f)
                buf[di + 2] = (src.b * s + buf[di + 2] * d).coerceIn(0f, 1f)
                buf[di + 3] = (src.a * s + buf[di + 3] * d).coerceIn(0f, 1f)
            }
        }
    }

    @Test
    fun bakeImageSampleColorAndMaskMatchReference() {
        val coords = listOf(0f, 0.05f, 0.25f, 0.5f, 0.73f, 0.99f, 1f)
        for (comps in 1..4) {
            val img = deterministicImage(7, 5, comps, 900 + comps)
            for (v in coords) {
                for (u in coords) {
                    val expected = refSampleColor(img, u, v)
                    val actual = img.sampleColor(u, v)
                    assertEquals(expected.r, actual.r, 1e-6f)
                    assertEquals(expected.g, actual.g, 1e-6f)
                    assertEquals(expected.b, actual.b, 1e-6f)
                    assertEquals(expected.a, actual.a, 1e-6f)
                    assertEquals(refSampleMask(img, u, v), img.sampleMask(u, v), 1e-6f)
                }
            }
        }
    }

    @Test
    fun optimizedTexturedDrawsMatchReferenceAcrossComponentsScalesAndBlends() {
        val sizes =
            listOf(
                Pair(12 to 10, 12 to 10),
                Pair(5 to 3, 16 to 12),
                Pair(17 to 13, 6 to 5),
                Pair(8 to 4, 8 to 9),
                Pair(9 to 5, 4 to 5),
            )
        for ((srcSize, dstSize) in sizes) {
            for (comps in 1..4) {
                for (mode in listOf("REPLACE", "ALPHA", "MASKED")) {
                    verifyTexturedDrawCase(srcSize.first, srcSize.second, dstSize.first, dstSize.second, comps, mode)
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun verifyTexturedDrawCase(
        sw: Int,
        sh: Int,
        dw: Int,
        dh: Int,
        comps: Int,
        mode: String,
    ) {
        val baseColor = BakeColor4(0.3f, 0.5f, 0.7f, 0.8f)
        val tint = BakeColor4(0.85f, 0.72f, 0.63f, 0.91f)
        val baseLayer = BakeLayerDef("base", BakeRenderPass.COLOR, fixedColor = baseColor)
        val gradImg = deterministicImage(sw, sh, 1, 1700 + sw * 31 + sh)
        val gradField = BakeCompositor.processAlphaGradient(gradImg, domain = 0.5f, weight = 0.6f)
        val tex = deterministicImage(sw, sh, comps, 2100 + comps * 97 + sw * 13 + sh)
        val alphaParam = BakeParamAlphaDef(1, "grad.tga", false, false, 0.5f, AvatarSex.BOTH, 0.6f, -1)
        val layer =
            when (mode) {
                "REPLACE" ->
                    BakeLayerDef(
                        "tex",
                        BakeRenderPass.COLOR,
                        writeAllChannels = true,
                        fixedColor = tint,
                        localTexture = 4,
                    )
                "ALPHA" ->
                    BakeLayerDef("tex", BakeRenderPass.COLOR, fixedColor = tint, localTexture = 4)
                else ->
                    BakeLayerDef(
                        "tex",
                        BakeRenderPass.COLOR,
                        fixedColor = tint,
                        localTexture = 4,
                        paramAlphas = listOf(alphaParam),
                    )
            }
        val set = setDef(w = dw, h = dh, clearAlpha = false, layers = listOf(baseLayer, layer))
        val inst =
            BakeLayerInstance(
                layer,
                image = tex,
                alphaImages = if (mode == "MASKED") mapOf(1 to gradImg) else emptyMap(),
                paramWeights = if (mode == "MASKED") mapOf(1 to 0.6f) else emptyMap(),
            )
        val actual = bake(set, listOf(BakeLayerInstance(baseLayer), inst)).image.data
        val expected = referenceTexturedComposite(dw, dh, baseColor, tint, tex, gradField, sw, sh, mode)
        assertArrayEquals("Mismatch for src=${sw}x$sh dst=${dw}x$dh comps=$comps mode=$mode", expected, actual)
    }

    @Suppress("LongParameterList")
    private fun referenceTexturedComposite(
        dw: Int,
        dh: Int,
        baseColor: BakeColor4,
        tint: BakeColor4,
        tex: BakeImage,
        gradField: FloatArray,
        sw: Int,
        sh: Int,
        mode: String,
    ): ByteArray {
        val buf = FloatArray(dw * dh * 4)
        fillBaseColor(buf, dw * dh, baseColor)
        if (mode == "MASKED") {
            applyRefMask(buf, dw, dh, gradField, sw, sh, tex, tint.a)
        }
        val minAlpha = if (mode == "REPLACE") 0f else 0.004f
        for (y in 0 until dh) {
            val v = (y + 0.5f) / dh
            for (x in 0 until dw) {
                val u = (x + 0.5f) / dw
                val src = refSampleColor(tex, u, v) * tint
                if (src.a >= minAlpha) refBlendPixel(buf, (y * dw + x) * 4, src, mode)
            }
        }
        return refQuantize(buf)
    }

    private fun fillBaseColor(
        buf: FloatArray,
        count: Int,
        baseColor: BakeColor4,
    ) {
        val s = baseColor.a
        val d = 1f - s
        for (i in 0 until count) {
            val di = i * 4
            buf[di] = (baseColor.r * s).coerceIn(0f, 1f)
            buf[di + 1] = (baseColor.g * s).coerceIn(0f, 1f)
            buf[di + 2] = (baseColor.b * s).coerceIn(0f, 1f)
            buf[di + 3] = (baseColor.a * s + 1f * d).coerceIn(0f, 1f)
        }
    }

    @Suppress("LongParameterList")
    private fun applyRefMask(
        buf: FloatArray,
        dw: Int,
        dh: Int,
        gradField: FloatArray,
        sw: Int,
        sh: Int,
        tex: BakeImage,
        tintAlpha: Float,
    ) {
        for (y in 0 until dh) {
            val v = (y + 0.5f) / dh
            for (x in 0 until dw) {
                val u = (x + 0.5f) / dw
                var m = refSampleField(gradField, sw, sh, u, v).coerceIn(0f, 1f)
                if (tex.components == 4) m = (m * refSampleComp(tex, 3, u, v)).coerceIn(0f, 1f)
                buf[(y * dw + x) * 4 + 3] = (m * tintAlpha).coerceIn(0f, 1f)
            }
        }
    }

    @Test
    fun optimizedMasksAndFinalAlphaMatchReferenceAcrossScales() {
        val sizes =
            listOf(
                Pair(10 to 8, 10 to 8),
                Pair(4 to 3, 12 to 9),
                Pair(15 to 11, 5 to 4),
            )
        for ((srcSize, dstSize) in sizes) {
            for (maskComps in 1..4) {
                verifyMaskAndFinalAlphaCase(srcSize.first, srcSize.second, dstSize.first, dstSize.second, maskComps)
            }
        }
    }

    private fun verifyMaskAndFinalAlphaCase(
        sw: Int,
        sh: Int,
        dw: Int,
        dh: Int,
        maskComps: Int,
    ) {
        val gradAdd = deterministicImage(sw, sh, 1, 3100 + sw)
        val gradMul = deterministicImage(sw, sh, 1, 3200 + sh)
        val fieldAdd = BakeCompositor.processAlphaGradient(gradAdd, domain = 0.4f, weight = 0.7f)
        val fieldMul = BakeCompositor.processAlphaGradient(gradMul, domain = 0f, weight = 0.35f)
        val staticAlphaImg = deterministicImage(sw, sh, maskComps, 3300 + maskComps * 17 + sw)
        val visMaskImg = deterministicImage(sw, sh, maskComps, 3400 + maskComps * 23 + sh)
        val tint = BakeColor4(0.9f, 0.8f, 0.7f, 1f)
        val carrier =
            BakeLayerDef(
                "carrier",
                BakeRenderPass.COLOR,
                fixedColor = tint,
                staticImageFile = "set_alpha.tga",
                staticImageIsMask = true,
                paramAlphas =
                    listOf(
                        BakeParamAlphaDef(1, "add.tga", false, false, 0.4f, AvatarSex.BOTH, 0.7f, -1),
                        BakeParamAlphaDef(2, "mul.tga", true, false, 0f, AvatarSex.BOTH, 0.35f, -1),
                    ),
            )
        val visMask = BakeLayerDef("vismask", BakeRenderPass.COLOR, visibilityMask = true, localTexture = 21)
        val set =
            setDef(
                w = dw,
                h = dh,
                clearAlpha = false,
                staticAlphaFile = "set_alpha.tga",
                layers = listOf(carrier, visMask),
            )
        val actual =
            bake(
                set,
                listOf(
                    BakeLayerInstance(
                        carrier,
                        staticImage = staticAlphaImg,
                        alphaImages = mapOf(1 to gradAdd, 2 to gradMul),
                        paramWeights = mapOf(1 to 0.7f, 2 to 0.35f),
                    ),
                    BakeLayerInstance(visMask, image = visMaskImg),
                ),
            ).image.data
        val expected =
            referenceMaskAndFinalAlpha(dw, dh, sw, sh, fieldAdd, fieldMul, staticAlphaImg, visMaskImg, tint)
        assertArrayEquals(
            "Mask/finalAlpha mismatch for src=${sw}x$sh dst=${dw}x$dh maskComps=$maskComps",
            expected,
            actual,
        )
    }

    @Suppress("LongParameterList")
    private fun referenceMaskAndFinalAlpha(
        dw: Int,
        dh: Int,
        sw: Int,
        sh: Int,
        fieldAdd: FloatArray,
        fieldMul: FloatArray,
        staticAlphaImg: BakeImage,
        visMaskImg: BakeImage,
        tint: BakeColor4,
    ): ByteArray {
        val buf = FloatArray(dw * dh * 4)
        for (y in 0 until dh) {
            val v = (y + 0.5f) / dh
            for (x in 0 until dw) {
                val u = (x + 0.5f) / dw
                val di = (y * dw + x) * 4
                var m = refSampleField(fieldAdd, sw, sh, u, v).coerceIn(0f, 1f)
                m = (m * refSampleField(fieldMul, sw, sh, u, v)).coerceIn(0f, 1f)
                if (staticAlphaImg.components == 1 || staticAlphaImg.components == 4) {
                    m = (m * refSampleMask(staticAlphaImg, u, v)).coerceIn(0f, 1f)
                }
                buf[di + 3] = m
                val src = refSampleColor(staticAlphaImg, u, v) * tint
                if (src.a >= 0.004f) refBlendPixel(buf, di, src, "MASKED")
                val sa = refSampleMask(staticAlphaImg, u, v)
                if (sa >= 0.004f) buf[di + 3] = sa
                buf[di + 3] = (buf[di + 3] * refSampleMask(visMaskImg, u, v)).coerceIn(0f, 1f)
            }
        }
        return refQuantize(buf)
    }

    @Test
    fun drawTexturedDoesNotAllocatePerPixelObjects() {
        val threadBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        val w = 256
        val h = 256
        val layers =
            List(4) { i ->
                BakeLayerDef(
                    "layer_$i",
                    BakeRenderPass.COLOR,
                    writeAllChannels = i == 0,
                    fixedColor = BakeColor4(0.95f, 0.9f, 0.85f, 1f),
                    localTexture = i,
                )
            }
        val set = setDef(w = w, h = h, layers = layers)
        val oneToOneInsts =
            layers.mapIndexed { i, def ->
                BakeLayerInstance(def, image = deterministicImage(w, h, 4, 4100 + i))
            }
        val scaledInsts =
            layers.mapIndexed { i, def ->
                BakeLayerInstance(def, image = deterministicImage(w / 2, h / 2, 4, 4200 + i))
            }

        repeat(3) {
            bake(set, oneToOneInsts)
            bake(set, scaledInsts)
        }

        val fixedBytes = w.toLong() * h * 4L * 4L + w.toLong() * h * 4L
        val maxTransientBytes = 256L * 1024L

        val before1to1 = threadBean.currentThreadAllocatedBytes
        bake(set, oneToOneInsts)
        val transient1to1 = (threadBean.currentThreadAllocatedBytes - before1to1) - fixedBytes
        assertTrue(
            "1:1 bake allocated $transient1to1 transient bytes (limit $maxTransientBytes)",
            transient1to1 < maxTransientBytes,
        )

        val beforeScaled = threadBean.currentThreadAllocatedBytes
        bake(set, scaledInsts)
        val transientScaled = (threadBean.currentThreadAllocatedBytes - beforeScaled) - fixedBytes
        assertTrue(
            "Scaled bake allocated $transientScaled transient bytes (limit $maxTransientBytes)",
            transientScaled < maxTransientBytes,
        )
    }
}
