package app.linkpoint.core.scene

import kotlin.math.floor

/**
 * A decoded image handed to the local baker ([BakeCompositor]): the core's
 * minimal platform-neutral raster. [data] is row-major, [components] bytes
 * per texel (1–4), and row 0 is the BOTTOM of the image (v = 0) — the same
 * orientation the core's `TextureData` uses after its flip, so a decoded
 * wearable texture can be wrapped without another flip.
 *
 * Texel reads follow the component expansion the core already uses for GPU
 * upload (`TextureOps.fromImage`): 1 component → grey, opaque; 2 → grey +
 * alpha; 3 → RGB, opaque; 4 → RGBA. Sampling is bilinear with clamp-to-edge
 * addressing and GL texel-centre mapping — the draw the viewer makes when it
 * stretches a layer over the layer-set rect (`gl_rect_2d_simple_tex` with
 * TAM_CLAMP; fetched/static textures filter linearly).
 */
class BakeImage(
    val width: Int,
    val height: Int,
    val components: Int,
    val data: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "BakeImage size must be positive: ${width}x$height" }
        require(components in 1..4) { "BakeImage components must be 1..4: $components" }
        require(data.size >= width * height * components) { "BakeImage data too small: ${data.size}" }
    }

    /** One stored component of texel (x, y) as 0..1; (x, y) are clamped to the image. */
    fun componentAt(
        x: Int,
        y: Int,
        c: Int,
    ): Float {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return BYTE_TO_FLOAT[data[(cy * width + cx) * components + c].toInt() and 0xFF]
    }

    /** The texel as RGBA floats, expanded per the class doc's rules. */
    fun colorAt(
        x: Int,
        y: Int,
    ): BakeColor4 =
        when (components) {
            1 -> componentAt(x, y, 0).let { BakeColor4(it, it, it, 1f) }
            2 -> BakeColor4(componentAt(x, y, 0), componentAt(x, y, 0), componentAt(x, y, 0), componentAt(x, y, 1))
            3 -> BakeColor4(componentAt(x, y, 0), componentAt(x, y, 1), componentAt(x, y, 2), 1f)
            else -> BakeColor4(componentAt(x, y, 0), componentAt(x, y, 1), componentAt(x, y, 2), componentAt(x, y, 3))
        }

    /**
     * The texel's mask value — what a mask multiply reads. The viewer's own
     * single-component mask path converts the image to RGBA with the value in
     * the alpha channel (`copyUnscaledAlphaMask`, used for static masks), so
     * 1 component reads as the value itself; 2/4 read the alpha component;
     * 3 (RGB, no alpha) reads 1.
     */
    fun maskAt(
        x: Int,
        y: Int,
    ): Float =
        when (components) {
            1 -> componentAt(x, y, 0)
            3 -> 1f
            else -> componentAt(x, y, components - 1)
        }

    /** Component index read by [maskAt]/[sampleMask], or -1 for 3-component images (constant 1). */
    internal fun maskComponentIndex(): Int =
        when (components) {
            1 -> 0
            3 -> -1
            else -> components - 1
        }

    /** Bilinear sample of one stored component at (u, v) in [0, 1], clamp-to-edge. */
    fun sampleComponent(
        c: Int,
        u: Float,
        v: Float,
    ): Float {
        val fx = u * width - 0.5f
        val fy = v * height - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val invTx = 1f - tx
        val invTy = 1f - ty
        val cx0 = x0.coerceIn(0, width - 1) * components + c
        val cx1 = (x0 + 1).coerceIn(0, width - 1) * components + c
        val rowStride = width * components
        val row0 = y0.coerceIn(0, height - 1) * rowStride
        val row1 = (y0 + 1).coerceIn(0, height - 1) * rowStride
        val d = data
        val lut = BYTE_TO_FLOAT
        val lo = lut[d[row0 + cx0].toInt() and 0xFF] * invTx + lut[d[row0 + cx1].toInt() and 0xFF] * tx
        val hi = lut[d[row1 + cx0].toInt() and 0xFF] * invTx + lut[d[row1 + cx1].toInt() and 0xFF] * tx
        return lo * invTy + hi * ty
    }

    /** Bilinear RGBA sample (components filtered in storage space, then expanded). */
    fun sampleColor(
        u: Float,
        v: Float,
    ): BakeColor4 {
        val fx = u * width - 0.5f
        val fy = v * height - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val invTx = 1f - tx
        val invTy = 1f - ty
        val cx0 = x0.coerceIn(0, width - 1) * components
        val cx1 = (x0 + 1).coerceIn(0, width - 1) * components
        val rowStride = width * components
        val row0 = y0.coerceIn(0, height - 1) * rowStride
        val row1 = (y0 + 1).coerceIn(0, height - 1) * rowStride
        val i00 = row0 + cx0
        val i10 = row0 + cx1
        val i01 = row1 + cx0
        val i11 = row1 + cx1
        return when (components) {
            1 -> {
                val g = bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy)
                BakeColor4(g, g, g, 1f)
            }
            2 -> {
                val g = bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy)
                val a = bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy)
                BakeColor4(g, g, g, a)
            }
            3 ->
                BakeColor4(
                    bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy),
                    bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy),
                    bilerpAt(i00 + 2, i10 + 2, i01 + 2, i11 + 2, tx, invTx, ty, invTy),
                    1f,
                )
            else ->
                BakeColor4(
                    bilerpAt(i00, i10, i01, i11, tx, invTx, ty, invTy),
                    bilerpAt(i00 + 1, i10 + 1, i01 + 1, i11 + 1, tx, invTx, ty, invTy),
                    bilerpAt(i00 + 2, i10 + 2, i01 + 2, i11 + 2, tx, invTx, ty, invTy),
                    bilerpAt(i00 + 3, i10 + 3, i01 + 3, i11 + 3, tx, invTx, ty, invTy),
                )
        }
    }

    /** Bilinear mask-value sample; see [maskAt] for the per-format reading. */
    fun sampleMask(
        u: Float,
        v: Float,
    ): Float =
        when (components) {
            1 -> sampleComponent(0, u, v)
            3 -> 1f
            else -> sampleComponent(components - 1, u, v)
        }

    @Suppress("LongParameterList")
    internal fun bilerpAt(
        i00: Int,
        i10: Int,
        i01: Int,
        i11: Int,
        tx: Float,
        invTx: Float,
        ty: Float,
        invTy: Float,
    ): Float {
        val d = data
        val lut = BYTE_TO_FLOAT
        val lo = lut[d[i00].toInt() and 0xFF] * invTx + lut[d[i10].toInt() and 0xFF] * tx
        val hi = lut[d[i01].toInt() and 0xFF] * invTx + lut[d[i11].toInt() and 0xFF] * tx
        return lo * invTy + hi * ty
    }

    /**
     * Direct 1:1 texel walk yielding expanded primitive RGBA floats per pixel without
     * heap allocations, hoisting component-count dispatch outside the pixel loop.
     */
    internal inline fun forEachTexelRgba(consumer: (pixelIndex: Int, r: Float, g: Float, b: Float, a: Float) -> Unit) {
        val d = data
        val lut = BYTE_TO_FLOAT
        val count = width * height
        when (components) {
            1 -> {
                for (p in 0 until count) {
                    val g = lut[d[p].toInt() and 0xFF]
                    consumer(p, g, g, g, 1f)
                }
            }
            2 -> {
                var si = 0
                for (p in 0 until count) {
                    val g = lut[d[si].toInt() and 0xFF]
                    val a = lut[d[si + 1].toInt() and 0xFF]
                    consumer(p, g, g, g, a)
                    si += 2
                }
            }
            3 -> {
                var si = 0
                for (p in 0 until count) {
                    val r = lut[d[si].toInt() and 0xFF]
                    val g = lut[d[si + 1].toInt() and 0xFF]
                    val b = lut[d[si + 2].toInt() and 0xFF]
                    consumer(p, r, g, b, 1f)
                    si += 3
                }
            }
            else -> {
                var si = 0
                for (p in 0 until count) {
                    val r = lut[d[si].toInt() and 0xFF]
                    val g = lut[d[si + 1].toInt() and 0xFF]
                    val b = lut[d[si + 2].toInt() and 0xFF]
                    val a = lut[d[si + 3].toInt() and 0xFF]
                    consumer(p, r, g, b, a)
                    si += 4
                }
            }
        }
    }

    companion object {
        /** Exact float values for unsigned byte 0..255 divided by 255f. */
        internal val BYTE_TO_FLOAT: FloatArray = FloatArray(256) { it / 255f }

        /** Wrap an RGBA8 buffer (4 bytes per texel, row 0 = bottom). */
        fun rgba(
            width: Int,
            height: Int,
            data: ByteArray,
        ): BakeImage = BakeImage(width, height, 4, data)

        /** A solid-colour image of one texel; sampling it yields that colour everywhere. */
        fun solid(color: BakeColor4): BakeImage {
            fun b(f: Float) = (f.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            return BakeImage(1, 1, 4, byteArrayOf(b(color.r), b(color.g), b(color.b), b(color.a)))
        }
    }
}
