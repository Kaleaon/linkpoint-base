package app.linkpoint.core.scene

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val HALF_TEXEL = 0.5f
private const val BYTE_MASK = 0xFF
private const val RGBA_STRIDE = 4
private const val ALPHA_OFFSET = 3
private const val COMP_1 = 1
private const val COMP_2 = 2
private const val COMP_3 = 3
private const val COMP_4 = 4
private const val CHANNEL_G = 1
private const val CHANNEL_B = 2
private const val CHANNEL_A = 3

private fun clamp01(v: Float): Float = min(1f, max(0f, v))

/**
 * Precomputed horizontal texel offsets (multiplied by element stride) and fractional
 * weights for one scaled layer pass of width `x0Off.size`.
 */
internal class BakeHorizontalLut(
    val x0Off: IntArray,
    val x1Off: IntArray,
    val tx: FloatArray,
) {
    companion object {
        fun build(
            srcWidth: Int,
            dstWidth: Int,
            stride: Int,
        ): BakeHorizontalLut {
            val x0Off = IntArray(dstWidth)
            val x1Off = IntArray(dstWidth)
            val txArr = FloatArray(dstWidth)
            val maxX = srcWidth - 1
            for (x in 0 until dstWidth) {
                val u = (x + HALF_TEXEL) / dstWidth
                val fx = u * srcWidth - HALF_TEXEL
                val x0 = floor(fx).toInt()
                txArr[x] = fx - x0
                x0Off[x] = x0.coerceIn(0, maxX) * stride
                x1Off[x] = (x0 + 1).coerceIn(0, maxX) * stride
            }
            return BakeHorizontalLut(x0Off, x1Off, txArr)
        }
    }
}

internal enum class BakeBlendMode { ALPHA, MASKED, REPLACE }

/**
 * Low-level primitive-float rasterization and sampling loops for [BakeCompositor].
 * Eliminates per-pixel `BakeColor4` allocations, hoists row-invariant vertical coordinates,
 * uses precomputed horizontal LUTs for scaled passes, and executes 1:1 direct texel reads
 * when source and target dimensions match.
 */
@Suppress("TooManyFunctions")
internal object BakeRasterOps {
    fun applyFlatAlphaParam(
        buf: FloatArray,
        pixelCount: Int,
        eff: Float,
        multiplyBlend: Boolean,
    ) {
        if (multiplyBlend) {
            for (i in 0 until pixelCount) {
                val ai = i * RGBA_STRIDE + ALPHA_OFFSET
                buf[ai] = clamp01(buf[ai] * eff)
            }
        } else {
            for (i in 0 until pixelCount) {
                val ai = i * RGBA_STRIDE + ALPHA_OFFSET
                buf[ai] = clamp01(buf[ai] + eff)
            }
        }
    }

    @Suppress("LongParameterList")
    fun applyGradientField(
        buf: FloatArray,
        w: Int,
        h: Int,
        field: FloatArray,
        fw: Int,
        fh: Int,
        multiplyBlend: Boolean,
    ) {
        if (fw == w && fh == h) {
            applyGradientField1to1(buf, w * h, field, multiplyBlend)
            return
        }
        val lut = BakeHorizontalLut.build(fw, w, 1)
        if (fw <= w) {
            applyGradientFieldUpscaled(buf, w, h, field, fw, fh, multiplyBlend, lut)
        } else {
            applyGradientFieldDownscaled(buf, w, h, field, fw, fh, multiplyBlend, lut)
        }
    }

    private fun applyGradientField1to1(
        buf: FloatArray,
        count: Int,
        field: FloatArray,
        multiplyBlend: Boolean,
    ) {
        if (multiplyBlend) {
            for (i in 0 until count) {
                val ai = i * RGBA_STRIDE + ALPHA_OFFSET
                buf[ai] = clamp01(buf[ai] * field[i])
            }
        } else {
            for (i in 0 until count) {
                val ai = i * RGBA_STRIDE + ALPHA_OFFSET
                buf[ai] = clamp01(buf[ai] + field[i])
            }
        }
    }

    @Suppress("LongParameterList")
    private fun applyGradientFieldUpscaled(
        buf: FloatArray,
        w: Int,
        h: Int,
        field: FloatArray,
        fw: Int,
        fh: Int,
        multiplyBlend: Boolean,
        lut: BakeHorizontalLut,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val maxY = fh - 1
        val vRow = FloatArray(fw)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * fh - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val invTy = 1f - ty
            val row0 = y0.coerceIn(0, maxY) * fw
            val row1 = (y0 + 1).coerceIn(0, maxY) * fw
            for (i in 0 until fw) {
                vRow[i] = field[row0 + i] * invTy + field[row1 + i] * ty
            }
            applyFieldVRowToBuf(buf, y * w * RGBA_STRIDE + ALPHA_OFFSET, w, vRow, x0Off, x1Off, txArr, multiplyBlend)
        }
    }

    @Suppress("LongParameterList")
    private fun applyFieldVRowToBuf(
        buf: FloatArray,
        startAi: Int,
        w: Int,
        vRow: FloatArray,
        x0Off: IntArray,
        x1Off: IntArray,
        txArr: FloatArray,
        multiplyBlend: Boolean,
    ) {
        var ai = startAi
        if (multiplyBlend) {
            for (x in 0 until w) {
                val tx = txArr[x]
                val value = vRow[x0Off[x]] * (1f - tx) + vRow[x1Off[x]] * tx
                buf[ai] = clamp01(buf[ai] * value)
                ai += RGBA_STRIDE
            }
        } else {
            for (x in 0 until w) {
                val tx = txArr[x]
                val value = vRow[x0Off[x]] * (1f - tx) + vRow[x1Off[x]] * tx
                buf[ai] = clamp01(buf[ai] + value)
                ai += RGBA_STRIDE
            }
        }
    }

    @Suppress("LongParameterList")
    private fun applyGradientFieldDownscaled(
        buf: FloatArray,
        w: Int,
        h: Int,
        field: FloatArray,
        fw: Int,
        fh: Int,
        multiplyBlend: Boolean,
        lut: BakeHorizontalLut,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val maxY = fh - 1
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * fh - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val invTy = 1f - ty
            val row0 = y0.coerceIn(0, maxY) * fw
            val row1 = (y0 + 1).coerceIn(0, maxY) * fw
            var ai = y * w * RGBA_STRIDE + ALPHA_OFFSET
            for (x in 0 until w) {
                val o0 = x0Off[x]
                val o1 = x1Off[x]
                val tx = txArr[x]
                val invTx = 1f - tx
                val lo = field[row0 + o0] * invTx + field[row0 + o1] * tx
                val hi = field[row1 + o0] * invTx + field[row1 + o1] * tx
                val value = lo * invTy + hi * ty
                buf[ai] = clamp01(if (multiplyBlend) buf[ai] * value else buf[ai] + value)
                ai += RGBA_STRIDE
            }
        }
    }

    fun multiplyMaskImage(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
    ) {
        val mc = img.maskComponentIndex()
        if (mc < 0) {
            for (i in 0 until w * h) {
                val ai = i * RGBA_STRIDE + ALPHA_OFFSET
                buf[ai] = clamp01(buf[ai])
            }
            return
        }
        multiplyComponentMask(buf, w, h, img, mc)
    }

    fun multiplyComponentMask(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        comp: Int,
    ) {
        if (img.width == w && img.height == h) {
            val d = img.data
            val fLut = BakeImage.BYTE_TO_FLOAT
            val comps = img.components
            var si = comp
            var ai = ALPHA_OFFSET
            val count = w * h
            for (i in 0 until count) {
                buf[ai] = clamp01(buf[ai] * fLut[d[si].toInt() and BYTE_MASK])
                si += comps
                ai += RGBA_STRIDE
            }
            return
        }
        val comps = img.components
        val rowStride = img.width * comps
        val maxY = img.height - 1
        if (img.width <= w) {
            multiplyComponentMaskUpscaled(buf, w, h, img, comp, rowStride, maxY)
            return
        }
        val lut = BakeHorizontalLut.build(img.width, w, comps)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride + comp
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride + comp
            val rowAi = y * w * RGBA_STRIDE + ALPHA_OFFSET
            forEachScaledComponentRow(img, row0, row1, ty, lut) { x, value ->
                val ai = rowAi + x * RGBA_STRIDE
                buf[ai] = clamp01(buf[ai] * value)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun multiplyComponentMaskUpscaled(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        comp: Int,
        rowStride: Int,
        maxY: Int,
    ) {
        val lut = BakeHorizontalLut.build(img.width, w, 1)
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val vRow = FloatArray(img.width)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride + comp
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride + comp
            interpolateVerticalComponentRow(img, row0, row1, ty, vRow)
            var ai = y * w * RGBA_STRIDE + ALPHA_OFFSET
            for (x in 0 until w) {
                val tx = txArr[x]
                val value = vRow[x0Off[x]] * (1f - tx) + vRow[x1Off[x]] * tx
                buf[ai] = clamp01(buf[ai] * value)
                ai += RGBA_STRIDE
            }
        }
    }

    fun replaceStaticAlpha(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        minAlpha: Float,
    ) {
        val mc = img.maskComponentIndex()
        if (mc < 0) {
            for (i in 0 until w * h) buf[i * RGBA_STRIDE + ALPHA_OFFSET] = 1f
            return
        }
        if (img.width == w && img.height == h) {
            val d = img.data
            val fLut = BakeImage.BYTE_TO_FLOAT
            val comps = img.components
            var si = mc
            var ai = ALPHA_OFFSET
            val count = w * h
            for (i in 0 until count) {
                val value = fLut[d[si].toInt() and BYTE_MASK]
                if (value >= minAlpha) buf[ai] = value
                si += comps
                ai += RGBA_STRIDE
            }
            return
        }
        val comps = img.components
        val lut = BakeHorizontalLut.build(img.width, w, comps)
        val rowStride = img.width * comps
        val maxY = img.height - 1
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride + mc
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride + mc
            val rowAi = y * w * RGBA_STRIDE + ALPHA_OFFSET
            forEachScaledComponentRow(img, row0, row1, ty, lut) { x, value ->
                if (value >= minAlpha) buf[rowAi + x * RGBA_STRIDE] = value
            }
        }
    }

    fun drawFill(
        buf: FloatArray,
        w: Int,
        h: Int,
        color: BakeColor4,
        blend: BakeBlendMode,
    ) {
        val sr = color.r
        val sg = color.g
        val sb = color.b
        val sa = color.a
        val count = w * h
        when (blend) {
            BakeBlendMode.REPLACE -> {
                var di = 0
                for (i in 0 until count) {
                    buf[di] = sr
                    buf[di + 1] = sg
                    buf[di + 2] = sb
                    buf[di + ALPHA_OFFSET] = sa
                    di += RGBA_STRIDE
                }
            }
            BakeBlendMode.ALPHA -> {
                val d = 1f - sa
                val rS = sr * sa
                val gS = sg * sa
                val bS = sb * sa
                val aS = sa * sa
                var di = 0
                for (i in 0 until count) {
                    buf[di] = clamp01(rS + buf[di] * d)
                    buf[di + 1] = clamp01(gS + buf[di + 1] * d)
                    buf[di + 2] = clamp01(bS + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(aS + buf[di + ALPHA_OFFSET] * d)
                    di += RGBA_STRIDE
                }
            }
            BakeBlendMode.MASKED -> {
                var di = 0
                for (i in 0 until count) {
                    val s = buf[di + ALPHA_OFFSET]
                    val d = 1f - s
                    buf[di] = clamp01(sr * s + buf[di] * d)
                    buf[di + 1] = clamp01(sg * s + buf[di + 1] * d)
                    buf[di + 2] = clamp01(sb * s + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(sa * s + buf[di + ALPHA_OFFSET] * d)
                    di += RGBA_STRIDE
                }
            }
        }
    }

    @Suppress("LongParameterList")
    fun drawTextured(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        blend: BakeBlendMode,
        minAlpha: Float,
    ) = BakeTextureRasterOps.drawTextured(buf, w, h, img, tint, blend, minAlpha)

    private fun interpolateVerticalComponentRow(
        img: BakeImage,
        row0WithComp: Int,
        row1WithComp: Int,
        ty: Float,
        outRow: FloatArray,
    ) {
        val d = img.data
        val fLut = BakeImage.BYTE_TO_FLOAT
        val comps = img.components
        val invTy = 1f - ty
        var s0 = row0WithComp
        var s1 = row1WithComp
        for (i in 0 until img.width) {
            outRow[i] = fLut[d[s0].toInt() and BYTE_MASK] * invTy + fLut[d[s1].toInt() and BYTE_MASK] * ty
            s0 += comps
            s1 += comps
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledComponentRow(
        img: BakeImage,
        row0WithComp: Int,
        row1WithComp: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, value: Float) -> Unit,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val invTy = 1f - ty
        val w = x0Off.size
        for (x in 0 until w) {
            val tx = txArr[x]
            val value =
                img.bilerpAt(
                    row0WithComp + x0Off[x],
                    row0WithComp + x1Off[x],
                    row1WithComp + x0Off[x],
                    row1WithComp + x1Off[x],
                    tx,
                    1f - tx,
                    ty,
                    invTy,
                )
            consumer(x, value)
        }
    }
}

@Suppress("TooManyFunctions")
internal object BakeTextureRasterOps {
    @Suppress("LongParameterList")
    fun drawTextured(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        blend: BakeBlendMode,
        minAlpha: Float,
    ) {
        if (img.width == w && img.height == h) {
            when (blend) {
                BakeBlendMode.REPLACE -> drawTextured1to1Replace(buf, img, tint, minAlpha)
                BakeBlendMode.ALPHA -> drawTextured1to1Alpha(buf, img, tint, minAlpha)
                BakeBlendMode.MASKED -> drawTextured1to1Masked(buf, img, tint, minAlpha)
            }
            return
        }
        if (img.width <= w) {
            val lut = BakeHorizontalLut.build(img.width, w, RGBA_STRIDE)
            when (blend) {
                BakeBlendMode.REPLACE -> drawTexturedUpscaledReplace(buf, w, h, img, tint, minAlpha, lut)
                BakeBlendMode.ALPHA -> drawTexturedUpscaledAlpha(buf, w, h, img, tint, minAlpha, lut)
                BakeBlendMode.MASKED -> drawTexturedUpscaledMasked(buf, w, h, img, tint, minAlpha, lut)
            }
        } else {
            val lut = BakeHorizontalLut.build(img.width, w, img.components)
            when (blend) {
                BakeBlendMode.REPLACE -> drawTexturedDownscaledReplace(buf, w, h, img, tint, minAlpha, lut)
                BakeBlendMode.ALPHA -> drawTexturedDownscaledAlpha(buf, w, h, img, tint, minAlpha, lut)
                BakeBlendMode.MASKED -> drawTexturedDownscaledMasked(buf, w, h, img, tint, minAlpha, lut)
            }
        }
    }

    private fun drawTextured1to1Replace(
        buf: FloatArray,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        img.forEachTexelRgba { p, r, g, b, a ->
            val sa = a * ta
            if (sa >= minAlpha) {
                val di = p * RGBA_STRIDE
                buf[di] = r * tr
                buf[di + 1] = g * tg
                buf[di + 2] = b * tb
                buf[di + ALPHA_OFFSET] = sa
            }
        }
    }

    private fun drawTextured1to1Alpha(
        buf: FloatArray,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        img.forEachTexelRgba { p, r, g, b, a ->
            val sa = a * ta
            if (sa >= minAlpha) {
                val di = p * RGBA_STRIDE
                val d = 1f - sa
                buf[di] = clamp01(r * tr * sa + buf[di] * d)
                buf[di + 1] = clamp01(g * tg * sa + buf[di + 1] * d)
                buf[di + 2] = clamp01(b * tb * sa + buf[di + 2] * d)
                buf[di + ALPHA_OFFSET] = clamp01(sa * sa + buf[di + ALPHA_OFFSET] * d)
            }
        }
    }

    private fun drawTextured1to1Masked(
        buf: FloatArray,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        img.forEachTexelRgba { p, r, g, b, a ->
            val sa = a * ta
            if (sa >= minAlpha) {
                val di = p * RGBA_STRIDE
                val s = buf[di + ALPHA_OFFSET]
                val d = 1f - s
                buf[di] = clamp01(r * tr * s + buf[di] * d)
                buf[di + 1] = clamp01(g * tg * s + buf[di + 1] * d)
                buf[di + 2] = clamp01(b * tb * s + buf[di + 2] * d)
                buf[di + ALPHA_OFFSET] = clamp01(sa * s + buf[di + ALPHA_OFFSET] * d)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedUpscaledReplace(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        val vRow = FloatArray(img.width * RGBA_STRIDE)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            interpolateVerticalRgbaRow(img, row0, row1, ty, tint, vRow)
            var di = y * w * RGBA_STRIDE
            for (x in 0 until w) {
                val o0 = x0Off[x]
                val o1 = x1Off[x]
                val tx = txArr[x]
                val invTx = 1f - tx
                val sa = vRow[o0 + CHANNEL_A] * invTx + vRow[o1 + CHANNEL_A] * tx
                if (sa >= minAlpha) {
                    buf[di] = vRow[o0] * invTx + vRow[o1] * tx
                    buf[di + 1] = vRow[o0 + CHANNEL_G] * invTx + vRow[o1 + CHANNEL_G] * tx
                    buf[di + 2] = vRow[o0 + CHANNEL_B] * invTx + vRow[o1 + CHANNEL_B] * tx
                    buf[di + ALPHA_OFFSET] = sa
                }
                di += RGBA_STRIDE
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedUpscaledAlpha(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        val vRow = FloatArray(img.width * RGBA_STRIDE)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            interpolateVerticalRgbaRow(img, row0, row1, ty, tint, vRow)
            var di = y * w * RGBA_STRIDE
            for (x in 0 until w) {
                val o0 = x0Off[x]
                val o1 = x1Off[x]
                val tx = txArr[x]
                val invTx = 1f - tx
                val sa = vRow[o0 + CHANNEL_A] * invTx + vRow[o1 + CHANNEL_A] * tx
                if (sa >= minAlpha) {
                    val sr = vRow[o0] * invTx + vRow[o1] * tx
                    val sg = vRow[o0 + CHANNEL_G] * invTx + vRow[o1 + CHANNEL_G] * tx
                    val sb = vRow[o0 + CHANNEL_B] * invTx + vRow[o1 + CHANNEL_B] * tx
                    val d = 1f - sa
                    buf[di] = clamp01(sr * sa + buf[di] * d)
                    buf[di + 1] = clamp01(sg * sa + buf[di + 1] * d)
                    buf[di + 2] = clamp01(sb * sa + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(sa * sa + buf[di + ALPHA_OFFSET] * d)
                }
                di += RGBA_STRIDE
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedUpscaledMasked(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        val vRow = FloatArray(img.width * RGBA_STRIDE)
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            interpolateVerticalRgbaRow(img, row0, row1, ty, tint, vRow)
            var di = y * w * RGBA_STRIDE
            for (x in 0 until w) {
                val o0 = x0Off[x]
                val o1 = x1Off[x]
                val tx = txArr[x]
                val invTx = 1f - tx
                val sa = vRow[o0 + CHANNEL_A] * invTx + vRow[o1 + CHANNEL_A] * tx
                if (sa >= minAlpha) {
                    val sr = vRow[o0] * invTx + vRow[o1] * tx
                    val sg = vRow[o0 + CHANNEL_G] * invTx + vRow[o1 + CHANNEL_G] * tx
                    val sb = vRow[o0 + CHANNEL_B] * invTx + vRow[o1 + CHANNEL_B] * tx
                    val s = buf[di + ALPHA_OFFSET]
                    val d = 1f - s
                    buf[di] = clamp01(sr * s + buf[di] * d)
                    buf[di + 1] = clamp01(sg * s + buf[di + 1] * d)
                    buf[di + 2] = clamp01(sb * s + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(sa * s + buf[di + ALPHA_OFFSET] * d)
                }
                di += RGBA_STRIDE
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedDownscaledReplace(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            val rowDi = y * w * RGBA_STRIDE
            forEachScaledRgbaRow(img, row0, row1, ty, lut) { x, r, g, b, a ->
                val sa = a * ta
                if (sa >= minAlpha) {
                    val di = rowDi + x * RGBA_STRIDE
                    buf[di] = r * tr
                    buf[di + 1] = g * tg
                    buf[di + 2] = b * tb
                    buf[di + ALPHA_OFFSET] = sa
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedDownscaledAlpha(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            val rowDi = y * w * RGBA_STRIDE
            forEachScaledRgbaRow(img, row0, row1, ty, lut) { x, r, g, b, a ->
                val sa = a * ta
                if (sa >= minAlpha) {
                    val di = rowDi + x * RGBA_STRIDE
                    val d = 1f - sa
                    buf[di] = clamp01(r * tr * sa + buf[di] * d)
                    buf[di + 1] = clamp01(g * tg * sa + buf[di + 1] * d)
                    buf[di + 2] = clamp01(b * tb * sa + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(sa * sa + buf[di + ALPHA_OFFSET] * d)
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawTexturedDownscaledMasked(
        buf: FloatArray,
        w: Int,
        h: Int,
        img: BakeImage,
        tint: BakeColor4,
        minAlpha: Float,
        lut: BakeHorizontalLut,
    ) {
        val tr = tint.r
        val tg = tint.g
        val tb = tint.b
        val ta = tint.a
        val rowStride = img.width * img.components
        val maxY = img.height - 1
        for (y in 0 until h) {
            val fy = (y + HALF_TEXEL) / h * img.height - HALF_TEXEL
            val y0 = floor(fy).toInt()
            val ty = fy - y0
            val row0 = y0.coerceIn(0, maxY) * rowStride
            val row1 = (y0 + 1).coerceIn(0, maxY) * rowStride
            val rowDi = y * w * RGBA_STRIDE
            forEachScaledRgbaRow(img, row0, row1, ty, lut) { x, r, g, b, a ->
                val sa = a * ta
                if (sa >= minAlpha) {
                    val di = rowDi + x * RGBA_STRIDE
                    val s = buf[di + ALPHA_OFFSET]
                    val d = 1f - s
                    buf[di] = clamp01(r * tr * s + buf[di] * d)
                    buf[di + 1] = clamp01(g * tg * s + buf[di + 1] * d)
                    buf[di + 2] = clamp01(b * tb * s + buf[di + 2] * d)
                    buf[di + ALPHA_OFFSET] = clamp01(sa * s + buf[di + ALPHA_OFFSET] * d)
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun interpolateVerticalRgbaRow(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        tint: BakeColor4,
        outRgba: FloatArray,
    ) {
        when (img.components) {
            COMP_1 -> interpolateVerticalRow1(img, row0, row1, ty, tint, outRgba)
            COMP_2 -> interpolateVerticalRow2(img, row0, row1, ty, tint, outRgba)
            COMP_3 -> interpolateVerticalRow3(img, row0, row1, ty, tint, outRgba)
            else -> interpolateVerticalRow4(img, row0, row1, ty, tint, outRgba)
        }
    }

    @Suppress("LongParameterList")
    private fun interpolateVerticalRow1(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        tint: BakeColor4,
        outRgba: FloatArray,
    ) {
        val d = img.data
        val fLut = BakeImage.BYTE_TO_FLOAT
        val invTy = 1f - ty
        var di = 0
        for (x in 0 until img.width) {
            val g = fLut[d[row0 + x].toInt() and BYTE_MASK] * invTy + fLut[d[row1 + x].toInt() and BYTE_MASK] * ty
            outRgba[di] = g * tint.r
            outRgba[di + CHANNEL_G] = g * tint.g
            outRgba[di + CHANNEL_B] = g * tint.b
            outRgba[di + CHANNEL_A] = tint.a
            di += RGBA_STRIDE
        }
    }

    @Suppress("LongParameterList")
    private fun interpolateVerticalRow2(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        tint: BakeColor4,
        outRgba: FloatArray,
    ) {
        val d = img.data
        val fLut = BakeImage.BYTE_TO_FLOAT
        val invTy = 1f - ty
        var s0 = row0
        var s1 = row1
        var di = 0
        for (x in 0 until img.width) {
            val g = fLut[d[s0].toInt() and BYTE_MASK] * invTy + fLut[d[s1].toInt() and BYTE_MASK] * ty
            val a = fLut[d[s0 + 1].toInt() and BYTE_MASK] * invTy + fLut[d[s1 + 1].toInt() and BYTE_MASK] * ty
            outRgba[di] = g * tint.r
            outRgba[di + CHANNEL_G] = g * tint.g
            outRgba[di + CHANNEL_B] = g * tint.b
            outRgba[di + CHANNEL_A] = a * tint.a
            s0 += COMP_2
            s1 += COMP_2
            di += RGBA_STRIDE
        }
    }

    @Suppress("LongParameterList")
    private fun interpolateVerticalRow3(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        tint: BakeColor4,
        outRgba: FloatArray,
    ) {
        val d = img.data
        val fLut = BakeImage.BYTE_TO_FLOAT
        val invTy = 1f - ty
        var s0 = row0
        var s1 = row1
        var di = 0
        for (x in 0 until img.width) {
            outRgba[di] = (fLut[d[s0].toInt() and BYTE_MASK] * invTy + fLut[d[s1].toInt() and BYTE_MASK] * ty) * tint.r
            outRgba[di + CHANNEL_G] =
                (fLut[d[s0 + 1].toInt() and BYTE_MASK] * invTy + fLut[d[s1 + 1].toInt() and BYTE_MASK] * ty) * tint.g
            outRgba[di + CHANNEL_B] =
                (fLut[d[s0 + 2].toInt() and BYTE_MASK] * invTy + fLut[d[s1 + 2].toInt() and BYTE_MASK] * ty) * tint.b
            outRgba[di + CHANNEL_A] = tint.a
            s0 += COMP_3
            s1 += COMP_3
            di += RGBA_STRIDE
        }
    }

    @Suppress("LongParameterList")
    private fun interpolateVerticalRow4(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        tint: BakeColor4,
        outRgba: FloatArray,
    ) {
        val d = img.data
        val fLut = BakeImage.BYTE_TO_FLOAT
        val invTy = 1f - ty
        var s0 = row0
        var s1 = row1
        var di = 0
        for (x in 0 until img.width) {
            outRgba[di] = (fLut[d[s0].toInt() and BYTE_MASK] * invTy + fLut[d[s1].toInt() and BYTE_MASK] * ty) * tint.r
            outRgba[di + CHANNEL_G] =
                (fLut[d[s0 + 1].toInt() and BYTE_MASK] * invTy + fLut[d[s1 + 1].toInt() and BYTE_MASK] * ty) * tint.g
            outRgba[di + CHANNEL_B] =
                (fLut[d[s0 + 2].toInt() and BYTE_MASK] * invTy + fLut[d[s1 + 2].toInt() and BYTE_MASK] * ty) * tint.b
            outRgba[di + CHANNEL_A] =
                (
                    fLut[d[s0 + CHANNEL_A].toInt() and BYTE_MASK] * invTy +
                        fLut[d[s1 + CHANNEL_A].toInt() and BYTE_MASK] * ty
                ) * tint.a
            s0 += COMP_4
            s1 += COMP_4
            di += RGBA_STRIDE
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledRgbaRow(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, r: Float, g: Float, b: Float, a: Float) -> Unit,
    ) {
        when (img.components) {
            COMP_1 -> forEachScaledRgbaRow1(img, row0, row1, ty, lut, consumer)
            COMP_2 -> forEachScaledRgbaRow2(img, row0, row1, ty, lut, consumer)
            COMP_3 -> forEachScaledRgbaRow3(img, row0, row1, ty, lut, consumer)
            else -> forEachScaledRgbaRow4(img, row0, row1, ty, lut, consumer)
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledRgbaRow1(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, r: Float, g: Float, b: Float, a: Float) -> Unit,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val invTy = 1f - ty
        for (x in x0Off.indices) {
            val tx = txArr[x]
            val g =
                img.bilerpAt(
                    row0 + x0Off[x],
                    row0 + x1Off[x],
                    row1 + x0Off[x],
                    row1 + x1Off[x],
                    tx,
                    1f - tx,
                    ty,
                    invTy,
                )
            consumer(x, g, g, g, 1f)
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledRgbaRow2(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, r: Float, g: Float, b: Float, a: Float) -> Unit,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val invTy = 1f - ty
        for (x in x0Off.indices) {
            val tx = txArr[x]
            val invTx = 1f - tx
            val i00 = row0 + x0Off[x]
            val i10 = row0 + x1Off[x]
            val i01 = row1 + x0Off[x]
            val i11 = row1 + x1Off[x]
            val g = img.bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy)
            val a = img.bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy)
            consumer(x, g, g, g, a)
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledRgbaRow3(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, r: Float, g: Float, b: Float, a: Float) -> Unit,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val invTy = 1f - ty
        for (x in x0Off.indices) {
            val tx = txArr[x]
            val invTx = 1f - tx
            val i00 = row0 + x0Off[x]
            val i10 = row0 + x1Off[x]
            val i01 = row1 + x0Off[x]
            val i11 = row1 + x1Off[x]
            val r = img.bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy)
            val g = img.bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy)
            val b = img.bilerpAt(i00 + 2, i10 + 2, i01 + 2, i11 + 2, tx, invTx, ty, invTy)
            consumer(x, r, g, b, 1f)
        }
    }

    @Suppress("LongParameterList")
    private inline fun forEachScaledRgbaRow4(
        img: BakeImage,
        row0: Int,
        row1: Int,
        ty: Float,
        lut: BakeHorizontalLut,
        consumer: (x: Int, r: Float, g: Float, b: Float, a: Float) -> Unit,
    ) {
        val x0Off = lut.x0Off
        val x1Off = lut.x1Off
        val txArr = lut.tx
        val invTy = 1f - ty
        for (x in x0Off.indices) {
            val tx = txArr[x]
            val invTx = 1f - tx
            val i00 = row0 + x0Off[x]
            val i10 = row0 + x1Off[x]
            val i01 = row1 + x0Off[x]
            val i11 = row1 + x1Off[x]
            val r = img.bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy)
            val g = img.bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy)
            val b = img.bilerpAt(i00 + 2, i10 + 2, i01 + 2, i11 + 2, tx, invTx, ty, invTy)
            val a =
                img.bilerpAt(
                    i00 + CHANNEL_A,
                    i10 + CHANNEL_A,
                    i01 + CHANNEL_A,
                    i11 + CHANNEL_A,
                    tx,
                    invTx,
                    ty,
                    invTy,
                )
            consumer(x, r, g, b, a)
        }
    }
}
