package app.linkpoint.core.image

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.CapabilityAssetCache
import app.linkpoint.core.net.Http
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.math.max

/** A texture ready for the GPU: RGBA8 mip levels, level 0 first, each level's first row being the *bottom* of the image (v = 0). */
class TextureData(
    val width: Int,
    val height: Int,
    val hasAlpha: Boolean,
    val levels: List<ByteArray>,
) {
    fun levelWidth(l: Int) = max(1, width shr l)

    fun levelHeight(l: Int) = max(1, height shr l)
}

object TextureOps {
    /** Expand a decoded image to RGBA, flip it so row 0 is the bottom, and build the full mip chain. */
    fun fromImage(img: J2kImage): TextureData {
        val w = img.width
        val h = img.height
        val c = img.components
        val rgba = ByteArray(w * h * 4)
        var hasAlpha = false
        for (y in 0 until h) {
            val srcRow = h - 1 - y // flip: SL texture space has v = 0 at the bottom
            for (x in 0 until w) {
                val s = (srcRow * w + x) * c
                val d = (y * w + x) * 4
                when (c) {
                    1 -> {
                        val g = img.data[s]
                        rgba[d] = g
                        rgba[d + 1] = g
                        rgba[d + 2] = g
                        rgba[d + 3] = -1
                    }
                    2 -> {
                        val g = img.data[s]
                        rgba[d] = g
                        rgba[d + 1] = g
                        rgba[d + 2] = g
                        rgba[d + 3] = img.data[s + 1]
                    }
                    3 -> {
                        rgba[d] = img.data[s]
                        rgba[d + 1] = img.data[s + 1]
                        rgba[d + 2] = img.data[s + 2]
                        rgba[d + 3] = -1
                    }
                    else -> {
                        rgba[d] = img.data[s]
                        rgba[d + 1] = img.data[s + 1]
                        rgba[d + 2] = img.data[s + 2]
                        rgba[d + 3] = img.data[s + 3]
                    }
                }
                if ((c == 2 || c == 4) && rgba[d + 3] != (-1).toByte()) {
                    hasAlpha = true
                }
            }
        }
        return TextureData(w, h, hasAlpha, mipChain(rgba, w, h))
    }

    /** Box-filtered mip chain down to 1x1. */
    fun mipChain(
        base: ByteArray,
        w: Int,
        h: Int,
    ): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        out += base
        var cw = w
        var ch = h
        var cur = base
        while (cw > 1 || ch > 1) {
            val nw = max(1, cw / 2)
            val nh = max(1, ch / 2)
            val next = ByteArray(nw * nh * 4)
            for (y in 0 until nh) {
                for (x in 0 until nw) {
                    val x0 = minOf(2 * x, cw - 1)
                    val x1 = minOf(2 * x + 1, cw - 1)
                    val y0 = minOf(2 * y, ch - 1)
                    val y1 = minOf(2 * y + 1, ch - 1)
                    for (k in 0..3) {
                        val s =
                            (cur[(y0 * cw + x0) * 4 + k].toInt() and 0xFF) +
                                (cur[(y0 * cw + x1) * 4 + k].toInt() and 0xFF) +
                                (cur[(y1 * cw + x0) * 4 + k].toInt() and 0xFF) +
                                (cur[(y1 * cw + x1) * 4 + k].toInt() and 0xFF)
                        next[(y * nw + x) * 4 + k] = ((s + 2) / 4).toByte()
                    }
                }
            }
            out += next
            cur = next
            cw = nw
            ch = nh
        }
        return out
    }
}

/**
 * Downloads textures from the region's GetTexture capability and decodes them (JPEG 2000). Large
 * textures are decoded at reduced resolution ([maxDimension]); results and failures are remembered.
 */
class TextureFetcher(
    http: Http,
    scope: CoroutineScope,
    capability: () -> String?,
    enabled: () -> Boolean = { true },
    private val maxDimension: Int = 512,
    maxConcurrent: Int = 2,
    maxIoConcurrent: Int = maxOf(maxConcurrent, 6),
    maxDecodeConcurrent: Int = maxConcurrent,
    decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val cache =
        CapabilityAssetCache(
            http = http,
            scope = scope,
            capability = capability,
            enabled = enabled,
            maxIoConcurrent = maxIoConcurrent,
            maxDecodeConcurrent = maxDecodeConcurrent,
            decodeDispatcher = decodeDispatcher,
            queryParam = "texture_id",
            headers = mapOf("Accept" to "image/x-j2c"),
            timeoutMs = 60_000,
            errorLabel = "Texture",
            decode = { _, body ->
                val first = J2kDecoder.decode(body, discardLevels = discardFor(body))
                TextureOps.fromImage(first)
            },
        )

    fun peek(id: Uuid): TextureData? = cache.peek(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    /**
     * Drop the decoded pixels of a finished texture once they have been uploaded elsewhere (the GPU), so they do not
     * pile up on the heap. Failures are kept so a bad texture is not requested again; a released texture is fetched
     * again only if it is requested again.
     */
    fun release(id: Uuid) = cache.release(id)

    val pending: Int get() = cache.pending

    /** Start the download if it has not started. Returns false while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Boolean = cache.request(id) != null

    /** How many resolution levels to drop so the larger side is at most [maxDimension]. */
    private fun discardFor(body: ByteArray): Int {
        val (w, h) = J2kHeader.size(body) ?: return 0
        var d = 0
        var m = max(w, h)
        while (m > maxDimension) {
            m = (m + 1) / 2
            d++
        }
        return d
    }

    fun clear() {
        cache.clear()
    }
}

/** Reads just the image size from a codestream or JP2 file. */
object J2kHeader {
    fun size(b: ByteArray): Pair<Int, Int>? {
        fun u16(p: Int) = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)

        fun u32(p: Int) = (u16(p) shl 16) or u16(p + 2)
        var p = 0
        if (b.size > 4 && u16(0) != 0xFF4F) {
            // JP2: find the codestream box.
            while (p + 8 <= b.size) {
                var len = u32(p).toLong() and 0xFFFFFFFFL
                val type = u32(p + 4)
                var header = 8
                if (len == 1L) {
                    if (p + 16 > b.size) return null
                    len = ((u32(p + 8).toLong() and 0xFFFFFFFFL) shl 32) or (u32(p + 12).toLong() and 0xFFFFFFFFL)
                    header = 16
                }
                val remaining = (b.size - p).toLong()
                if (len == 0L) len = remaining
                if (len < header || len > remaining) return null
                if (type == 0x6A703263) {
                    p += header
                    break
                }
                p += len.toInt()
            }
        }
        if (p + 2 + 40 > b.size || u16(p) != 0xFF4F || u16(p + 2) != 0xFF51) return null
        val xsiz = u32(p + 8).toLong() and 0xFFFFFFFFL
        val ysiz = u32(p + 12).toLong() and 0xFFFFFFFFL
        val xo = u32(p + 16).toLong() and 0xFFFFFFFFL
        val yo = u32(p + 20).toLong() and 0xFFFFFFFFL
        val w = xsiz - xo
        val h = ysiz - yo
        val validRange = 1L..Int.MAX_VALUE.toLong()
        return if (w in validRange && h in validRange) w.toInt() to h.toInt() else null
    }
}
