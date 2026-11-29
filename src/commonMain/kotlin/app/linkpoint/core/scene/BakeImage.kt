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
    fun componentAt(x: Int, y: Int, c: Int): Float {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return (data[(cy * width + cx) * components + c].toInt() and 0xFF) / 255f
    }

    /** The texel as RGBA floats, expanded per the class doc's rules. */
    fun colorAt(x: Int, y: Int): BakeColor4 = when (components) {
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
    fun maskAt(x: Int, y: Int): Float = when (components) {
        1 -> componentAt(x, y, 0)
        3 -> 1f
        else -> componentAt(x, y, components - 1)
    }

    /** Bilinear sample of one stored component at (u, v) in [0, 1], clamp-to-edge. */
    fun sampleComponent(c: Int, u: Float, v: Float): Float {
        val fx = u * width - 0.5f
        val fy = v * height - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val lo = componentAt(x0, y0, c) * (1f - tx) + componentAt(x0 + 1, y0, c) * tx
        val hi = componentAt(x0, y0 + 1, c) * (1f - tx) + componentAt(x0 + 1, y0 + 1, c) * tx
        return lo * (1f - ty) + hi * ty
    }

    /** Bilinear RGBA sample (components filtered in storage space, then expanded). */
    fun sampleColor(u: Float, v: Float): BakeColor4 = when (components) {
        1 -> sampleComponent(0, u, v).let { BakeColor4(it, it, it, 1f) }
        2 -> BakeColor4(sampleComponent(0, u, v), sampleComponent(0, u, v), sampleComponent(0, u, v), sampleComponent(1, u, v))
        3 -> BakeColor4(sampleComponent(0, u, v), sampleComponent(1, u, v), sampleComponent(2, u, v), 1f)
        else -> BakeColor4(sampleComponent(0, u, v), sampleComponent(1, u, v), sampleComponent(2, u, v), sampleComponent(3, u, v))
    }

    /** Bilinear mask-value sample; see [maskAt] for the per-format reading. */
    fun sampleMask(u: Float, v: Float): Float = when (components) {
        1 -> sampleComponent(0, u, v)
        3 -> 1f
        else -> sampleComponent(components - 1, u, v)
    }

    companion object {
        /** Wrap an RGBA8 buffer (4 bytes per texel, row 0 = bottom). */
        fun rgba(width: Int, height: Int, data: ByteArray): BakeImage = BakeImage(width, height, 4, data)

        /** A solid-colour image of one texel; sampling it yields that colour everywhere. */
        fun solid(color: BakeColor4): BakeImage {
            fun b(f: Float) = (f.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            return BakeImage(1, 1, 4, byteArrayOf(b(color.r), b(color.g), b(color.b), b(color.a)))
        }
    }
}
