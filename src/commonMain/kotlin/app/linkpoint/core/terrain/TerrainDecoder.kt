package app.linkpoint.core.terrain

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile

/** One decoded 16x16 patch of heights, in metres. [x] and [y] index the 16x16 grid of patches in the region. */
class TerrainPatch(
    val x: Int,
    val y: Int,
    val heights: FloatArray,
)

/**
 * Decodes the simulator's LayerData terrain compression: a per-patch header, a run-length coded
 * block of quantised DCT coefficients in zig-zag order, dequantisation and a 16x16 inverse DCT.
 * Ported from the layout used by the open-source libopenmetaverse decoder.
 */
object TerrainDecoder {
    const val LAYER_LAND = 0x4C
    const val PATCH_SIZE = 16
    const val PATCHES_PER_EDGE = 16
    private const val PATCH_SAMPLES = 256
    private const val END_OF_PATCHES = 97
    private const val OO_SQRT2 = 0.7071067811865475f
    private const val DC_SCALE = 1f / 16f
    private const val OOSOB = 2f / 16f
    private const val ODD_INDEX_MASK = 0xAAAA
    private const val WORD_BITS_MASK = 0x0F
    private const val PATCH_X_SHIFT = 5
    private const val PATCH_Y_MASK = 0x1F
    private const val PREQUANT_SHIFT = 4
    private const val HEADER_STRIDE_BITS = 16
    private const val HEADER_BYTE_BITS = 8
    private const val HEADER_RANGE_BITS = 16
    private const val HEADER_PATCH_IDS_BITS = 10
    private const val LAST_INDEX = 15
    private const val MASK_SLOTS = 3

    private val dequantize = FloatArray(PATCH_SAMPLES) { 1f + 2f * ((it % PATCH_SIZE) + (it / PATCH_SIZE)) }

    /** Zig-zag order: copyMatrix[row * 16 + col] is the index in the coded stream. */
    val copyMatrix =
        IntArray(PATCH_SAMPLES).also { m ->
            var diag = false
            var right = true
            var i = 0
            var j = 0
            var count = 0
            while (i < PATCH_SIZE && j < PATCH_SIZE) {
                m[j * PATCH_SIZE + i] = count++
                if (!diag) {
                    if (right) {
                        if (i < LAST_INDEX) i++ else j++
                        right = false
                        diag = true
                    } else {
                        if (j < LAST_INDEX) j++ else i++
                        right = true
                        diag = true
                    }
                } else {
                    if (right) {
                        i++
                        j--
                        if (i == LAST_INDEX || j == 0) diag = false
                    } else {
                        i--
                        j++
                        if (j == LAST_INDEX || i == 0) diag = false
                    }
                }
            }
        }

    /** Inverse zig-zag order: unzigzag[z] is the row * 16 + col index in the 16x16 block. */
    private val unzigzag =
        IntArray(PATCH_SAMPLES).also { inv ->
            for (i in 0 until PATCH_SAMPLES) inv[copyMatrix[i]] = i
        }

    /** Dequantization weights ordered by zig-zag stream index. */
    private val dequantZigzag = FloatArray(PATCH_SAMPLES) { dequantize[unzigzag[it]] }

    internal class PatchScratch {
        val block = FloatArray(PATCH_SAMPLES)
        val tmp = FloatArray(PATCH_SAMPLES)
        val evenBuf = FloatArray(PATCH_SIZE / 2)
        val oddBuf = FloatArray(PATCH_SIZE / 2)
        val masks = IntArray(MASK_SLOTS)
        var dirtyColMask = 0
        var scale = 0f
        var addval = 0f
    }

    class Group(
        val type: Int,
        val patchSize: Int,
        val patches: List<TerrainPatch>,
    )

    /** Decode a LayerData payload. Returns patches decoded before any damage; malformed data throws IllegalArgumentException. */
    fun decode(data: ByteArray): Group {
        val r = BitReader(data)
        r.int(HEADER_STRIDE_BITS) // stride
        val patchSize = r.int(HEADER_BYTE_BITS)
        val type = r.int(HEADER_BYTE_BITS)
        require(patchSize == PATCH_SIZE) { "Unsupported terrain patch size $patchSize" }
        val patches = ArrayList<TerrainPatch>()
        if (type != LAYER_LAND) return Group(type, patchSize, patches)
        val scratch = PatchScratch()
        while (true) {
            val quantWBits = r.int(HEADER_BYTE_BITS)
            if (quantWBits == END_OF_PATCHES) break
            val dcOffset = r.float()
            val range = r.int(HEADER_RANGE_BITS)
            val patchIds = r.int(HEADER_PATCH_IDS_BITS)
            val wordBits = (quantWBits and WORD_BITS_MASK) + 2
            val px = patchIds shr PATCH_X_SHIFT
            val py = patchIds and PATCH_Y_MASK
            require(px < PATCHES_PER_EDGE && py < PATCHES_PER_EDGE) {
                "Terrain patch $px,$py is outside the region"
            }
            r.decodeRleBlock(scratch.block, unzigzag, dequantZigzag, wordBits, scratch.masks)
            patches += TerrainPatch(px, py, reconstruct(scratch, quantWBits, range, dcOffset))
        }
        return Group(type, patchSize, patches)
    }

    private fun reconstruct(
        scratch: PatchScratch,
        quantWBits: Int,
        range: Int,
        dcOffset: Float,
    ): FloatArray {
        val prequant = (quantWBits shr PREQUANT_SHIFT) + 2
        val quantize = 1 shl prequant
        val mult = (1f / quantize) * range
        val addval = mult * (1 shl (prequant - 1)) + dcOffset

        val lastNonZero = scratch.masks[0]
        if (lastNonZero <= 0) {
            val h =
                if (lastNonZero == 0) {
                    val dc = scratch.block[0]
                    scratch.block[0] = 0f
                    dc * DC_SCALE * mult + addval
                } else {
                    addval
                }
            return FloatArray(PATCH_SAMPLES).also { it.fill(h) }
        }

        val colMask = scratch.masks[1]
        val rowMask = scratch.masks[2]
        runVerticalPass(scratch, colMask, rowMask)
        return runHorizontalPass(scratch, colMask, OOSOB * mult, addval)
    }

    private fun runVerticalPass(
        scratch: PatchScratch,
        colMask: Int,
        rowMask: Int,
    ) {
        val block = scratch.block
        val tmp = scratch.tmp
        var toClear = scratch.dirtyColMask and colMask.inv()
        while (toClear != 0) {
            val c = toClear.countTrailingZeroBits()
            FastIdct16.fillColumn(tmp, c, 0f)
            toClear = toClear and (toClear - 1)
        }
        scratch.dirtyColMask = colMask

        val oddRowsNonZero = (rowMask and ODD_INDEX_MASK) != 0
        var activeCols = colMask
        while (activeCols != 0) {
            val c = activeCols.countTrailingZeroBits()
            if (rowMask == 1) {
                FastIdct16.fillColumn(tmp, c, block[c] * OO_SQRT2)
            } else {
                FastIdct16.idct16Column(scratch, c, oddRowsNonZero)
            }
            activeCols = activeCols and (activeCols - 1)
        }
        block.fill(0f)
    }

    private fun runHorizontalPass(
        scratch: PatchScratch,
        colMask: Int,
        scale: Float,
        addval: Float,
    ): FloatArray {
        val tmp = scratch.tmp
        val heights = FloatArray(PATCH_SAMPLES)
        if (colMask == 1) {
            val dcScale = OO_SQRT2 * scale
            for (line in 0 until PATCH_SIZE) {
                val ls = line * PATCH_SIZE
                val h = tmp[ls] * dcScale + addval
                heights.fill(h, ls, ls + PATCH_SIZE)
            }
            return heights
        }
        scratch.scale = scale
        scratch.addval = addval
        val oddColsNonZero = (colMask and ODD_INDEX_MASK) != 0
        for (line in 0 until PATCH_SIZE) {
            FastIdct16.idct16RowScaled(scratch, line * PATCH_SIZE, heights, oddColsNonZero)
        }
        return heights
    }
}

/** Separable sparse-aware Lee butterfly 16-point 1D IDCT helpers for [TerrainDecoder]. */
private object FastIdct16 {
    private const val OO_SQRT2 = 0.70710677f

    // Row index offsets for a 16x16 block (row * 16).
    private const val R1 = 16
    private const val R2 = 32
    private const val R3 = 48
    private const val R4 = 64
    private const val R5 = 80
    private const val R6 = 96
    private const val R7 = 112
    private const val R8 = 128
    private const val R9 = 144
    private const val R10 = 160
    private const val R11 = 176
    private const val R12 = 192
    private const val R13 = 208
    private const val R14 = 224
    private const val R15 = 240

    // Sample index constants for 16-point IDCT butterflies.
    private const val I0 = 0
    private const val I1 = 1
    private const val I2 = 2
    private const val I3 = 3
    private const val I4 = 4
    private const val I5 = 5
    private const val I6 = 6
    private const val I7 = 7
    private const val I8 = 8
    private const val I9 = 9
    private const val I10 = 10
    private const val I11 = 11
    private const val I12 = 12
    private const val I13 = 13
    private const val I14 = 14
    private const val I15 = 15

    // Compile-time Lee 16-point IDCT constants (Double-precision values rounded to Float).
    private const val C2 = 0.9238795f // cos(PI / 8)
    private const val C4 = 0.70710677f // cos(PI / 4)
    private const val C6 = 0.38268343f // cos(3 * PI / 8)
    private const val INV_2COS16_0 = 0.5097956f // 0.5 / cos(1 * PI / 16)
    private const val INV_2COS16_1 = 0.6013449f // 0.5 / cos(3 * PI / 16)
    private const val INV_2COS16_2 = 0.8999762f // 0.5 / cos(5 * PI / 16)
    private const val INV_2COS16_3 = 2.5629156f // 0.5 / cos(7 * PI / 16)
    private const val INV_2COS32_0 = 0.5024193f // 0.5 / cos(1 * PI / 32)
    private const val INV_2COS32_1 = 0.5224986f // 0.5 / cos(3 * PI / 32)
    private const val INV_2COS32_2 = 0.56694406f // 0.5 / cos(5 * PI / 32)
    private const val INV_2COS32_3 = 0.6468218f // 0.5 / cos(7 * PI / 32)
    private const val INV_2COS32_4 = 0.7881546f // 0.5 / cos(9 * PI / 32)
    private const val INV_2COS32_5 = 1.0606776f // 0.5 / cos(11 * PI / 32)
    private const val INV_2COS32_6 = 1.722447f // 0.5 / cos(13 * PI / 32)
    private const val INV_2COS32_7 = 5.1011486f // 0.5 / cos(15 * PI / 32)

    fun fillColumn(
        tmp: FloatArray,
        c: Int,
        value: Float,
    ) {
        tmp[c] = value
        tmp[R1 + c] = value
        tmp[R2 + c] = value
        tmp[R3 + c] = value
        tmp[R4 + c] = value
        tmp[R5 + c] = value
        tmp[R6 + c] = value
        tmp[R7 + c] = value
        tmp[R8 + c] = value
        tmp[R9 + c] = value
        tmp[R10 + c] = value
        tmp[R11 + c] = value
        tmp[R12 + c] = value
        tmp[R13 + c] = value
        tmp[R14 + c] = value
        tmp[R15 + c] = value
    }

    fun idct16Column(
        scratch: TerrainDecoder.PatchScratch,
        c: Int,
        oddNonZero: Boolean,
    ) {
        val block = scratch.block
        val tmp = scratch.tmp
        val e = scratch.evenBuf
        e[I0] = block[c] * OO_SQRT2
        e[I1] = block[R2 + c]
        e[I2] = block[R4 + c]
        e[I3] = block[R6 + c]
        e[I4] = block[R8 + c]
        e[I5] = block[R10 + c]
        e[I6] = block[R12 + c]
        e[I7] = block[R14 + c]
        idct8InPlace(e)

        if (!oddNonZero) {
            writeSymmetricColumn(tmp, c, e)
            return
        }

        val x1 = block[R1 + c]
        val x3 = block[R3 + c]
        val x5 = block[R5 + c]
        val x7 = block[R7 + c]
        val x9 = block[R9 + c]
        val x11 = block[R11 + c]
        val x13 = block[R13 + c]
        val x15 = block[R15 + c]
        val o = scratch.oddBuf
        o[I0] = x1
        o[I1] = x1 + x3
        o[I2] = x3 + x5
        o[I3] = x5 + x7
        o[I4] = x7 + x9
        o[I5] = x9 + x11
        o[I6] = x11 + x13
        o[I7] = x13 + x15
        idct8InPlace(o)
        writeCombinedColumn(tmp, c, e, o)
    }

    private fun writeSymmetricColumn(
        tmp: FloatArray,
        c: Int,
        e: FloatArray,
    ) {
        tmp[c] = e[I0]
        tmp[R15 + c] = e[I0]
        tmp[R1 + c] = e[I1]
        tmp[R14 + c] = e[I1]
        tmp[R2 + c] = e[I2]
        tmp[R13 + c] = e[I2]
        tmp[R3 + c] = e[I3]
        tmp[R12 + c] = e[I3]
        tmp[R4 + c] = e[I4]
        tmp[R11 + c] = e[I4]
        tmp[R5 + c] = e[I5]
        tmp[R10 + c] = e[I5]
        tmp[R6 + c] = e[I6]
        tmp[R9 + c] = e[I6]
        tmp[R7 + c] = e[I7]
        tmp[R8 + c] = e[I7]
    }

    private fun writeCombinedColumn(
        tmp: FloatArray,
        c: Int,
        e: FloatArray,
        o: FloatArray,
    ) {
        val o0 = o[I0] * INV_2COS32_0
        val o1 = o[I1] * INV_2COS32_1
        val o2 = o[I2] * INV_2COS32_2
        val o3 = o[I3] * INV_2COS32_3
        val o4 = o[I4] * INV_2COS32_4
        val o5 = o[I5] * INV_2COS32_5
        val o6 = o[I6] * INV_2COS32_6
        val o7 = o[I7] * INV_2COS32_7
        tmp[c] = e[I0] + o0
        tmp[R15 + c] = e[I0] - o0
        tmp[R1 + c] = e[I1] + o1
        tmp[R14 + c] = e[I1] - o1
        tmp[R2 + c] = e[I2] + o2
        tmp[R13 + c] = e[I2] - o2
        tmp[R3 + c] = e[I3] + o3
        tmp[R12 + c] = e[I3] - o3
        tmp[R4 + c] = e[I4] + o4
        tmp[R11 + c] = e[I4] - o4
        tmp[R5 + c] = e[I5] + o5
        tmp[R10 + c] = e[I5] - o5
        tmp[R6 + c] = e[I6] + o6
        tmp[R9 + c] = e[I6] - o6
        tmp[R7 + c] = e[I7] + o7
        tmp[R8 + c] = e[I7] - o7
    }

    fun idct16RowScaled(
        scratch: TerrainDecoder.PatchScratch,
        ls: Int,
        heights: FloatArray,
        oddNonZero: Boolean,
    ) {
        val tmp = scratch.tmp
        val scale = scratch.scale
        val addval = scratch.addval
        val e = scratch.evenBuf
        e[I0] = tmp[ls] * OO_SQRT2
        e[I1] = tmp[ls + I2]
        e[I2] = tmp[ls + I4]
        e[I3] = tmp[ls + I6]
        e[I4] = tmp[ls + I8]
        e[I5] = tmp[ls + I10]
        e[I6] = tmp[ls + I12]
        e[I7] = tmp[ls + I14]
        idct8InPlace(e)

        if (!oddNonZero) {
            writeSymmetricRowScaled(heights, ls, e, scale, addval)
            return
        }

        val x1 = tmp[ls + I1]
        val x3 = tmp[ls + I3]
        val x5 = tmp[ls + I5]
        val x7 = tmp[ls + I7]
        val x9 = tmp[ls + I9]
        val x11 = tmp[ls + I11]
        val x13 = tmp[ls + I13]
        val x15 = tmp[ls + I15]
        val o = scratch.oddBuf
        o[I0] = x1
        o[I1] = x1 + x3
        o[I2] = x3 + x5
        o[I3] = x5 + x7
        o[I4] = x7 + x9
        o[I5] = x9 + x11
        o[I6] = x11 + x13
        o[I7] = x13 + x15
        idct8InPlace(o)
        writeCombinedRowScaled(heights, ls, scratch, scale, addval)
    }

    private fun writeSymmetricRowScaled(
        heights: FloatArray,
        ls: Int,
        e: FloatArray,
        scale: Float,
        addval: Float,
    ) {
        val v0 = e[I0] * scale + addval
        heights[ls] = v0
        heights[ls + I15] = v0
        val v1 = e[I1] * scale + addval
        heights[ls + I1] = v1
        heights[ls + I14] = v1
        val v2 = e[I2] * scale + addval
        heights[ls + I2] = v2
        heights[ls + I13] = v2
        val v3 = e[I3] * scale + addval
        heights[ls + I3] = v3
        heights[ls + I12] = v3
        val v4 = e[I4] * scale + addval
        heights[ls + I4] = v4
        heights[ls + I11] = v4
        val v5 = e[I5] * scale + addval
        heights[ls + I5] = v5
        heights[ls + I10] = v5
        val v6 = e[I6] * scale + addval
        heights[ls + I6] = v6
        heights[ls + I9] = v6
        val v7 = e[I7] * scale + addval
        heights[ls + I7] = v7
        heights[ls + I8] = v7
    }

    private val inv2Cos32 =
        floatArrayOf(
            INV_2COS32_0,
            INV_2COS32_1,
            INV_2COS32_2,
            INV_2COS32_3,
            INV_2COS32_4,
            INV_2COS32_5,
            INV_2COS32_6,
            INV_2COS32_7,
        )

    private fun writeCombinedRowScaled(
        heights: FloatArray,
        ls: Int,
        scratch: TerrainDecoder.PatchScratch,
        scale: Float,
        addval: Float,
    ) {
        val e = scratch.evenBuf
        val o = scratch.oddBuf
        val factors = inv2Cos32
        for (i in 0 until I8) {
            val oi = o[i] * factors[i]
            val ei = e[i]
            heights[ls + i] = (ei + oi) * scale + addval
            heights[ls + I15 - i] = (ei - oi) * scale + addval
        }
    }

    private fun idct8InPlace(w: FloatArray) {
        val w0 = w[I0]
        val w1 = w[I1]
        val w2 = w[I2]
        val w3 = w[I3]
        val w4 = w[I4]
        val w5 = w[I5]
        val w6 = w[I6]
        val w7 = w[I7]

        val w4c4 = w4 * C4
        val e0 = w0 + w4c4
        val e1 = w0 - w4c4
        val o0 = w2 * C2 + w6 * C6
        val o1 = w2 * C6 - w6 * C2
        val ee0 = e0 + o0
        val ee3 = e0 - o0
        val ee1 = e1 + o1
        val ee2 = e1 - o1

        val p0 = w1
        val p1 = w1 + w3
        val p2 = w3 + w5
        val p3 = w5 + w7
        val p2c4 = p2 * C4
        val pe0 = p0 + p2c4
        val pe1 = p0 - p2c4
        val po0 = p1 * C2 + p3 * C6
        val po1 = p1 * C6 - p3 * C2
        val eo0 = (pe0 + po0) * INV_2COS16_0
        val eo1 = (pe1 + po1) * INV_2COS16_1
        val eo2 = (pe1 - po1) * INV_2COS16_2
        val eo3 = (pe0 - po0) * INV_2COS16_3

        w[I0] = ee0 + eo0
        w[I7] = ee0 - eo0
        w[I1] = ee1 + eo1
        w[I6] = ee1 - eo1
        w[I2] = ee2 + eo2
        w[I5] = ee2 - eo2
        w[I3] = ee3 + eo3
        w[I4] = ee3 - eo3
    }
}

/** The 256 x 256 height samples of a region, filled in patch by patch as LayerData arrives. */
class Heightmap {
    val heights = FloatArray(SIZE * SIZE)
    private val have = BooleanArray(16 * 16)

    // `@Synchronized` is JVM-only; the seam-#8 lock form (an explicit
    // SynchronizedObject) is the common spelling of the same mutual
    // exclusion, and `@Volatile` above is now kotlin.concurrent's.
    private val lock = SynchronizedObject()

    @Volatile var version = 0
        private set
    val patchCount: Int get() = have.count { it }
    val isComplete: Boolean get() = have.all { it }

    fun put(p: TerrainPatch) =
        synchronized(lock) {
            for (j in 0 until 16) {
                for (i in 0 until 16) {
                    heights[(p.y * 16 + j) * SIZE + (p.x * 16 + i)] =
                        p.heights[j * 16 + i]
                }
            }
            have[p.y * 16 + p.x] = true
            version++
        }

    fun clear() =
        synchronized(lock) {
            heights.fill(0f)
            have.fill(false)
            version++
        }

    fun has(
        px: Int,
        py: Int,
    ) = have[py * 16 + px]

    /** Height at a region position, or null if that patch has not arrived. */
    fun at(
        x: Float,
        y: Float,
    ): Float? {
        val ix = x.toInt().coerceIn(0, SIZE - 1)
        val iy = y.toInt().coerceIn(0, SIZE - 1)
        return if (have[(iy / 16) * 16 + ix / 16]) heights[iy * SIZE + ix] else null
    }

    companion object {
        const val SIZE = 256
    }
}
