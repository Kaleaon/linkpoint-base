package app.linkpoint.core

import app.linkpoint.core.terrain.BitReader
import app.linkpoint.core.terrain.BitWriter
import app.linkpoint.core.terrain.TerrainDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.random.Random

class TerrainDecoderOptimizationTest {
    private val refDequantize = FloatArray(PATCH_SAMPLES) { 1f + 2f * ((it % PATCH_SIZE) + (it / PATCH_SIZE)) }
    private val refCosines =
        FloatArray(PATCH_SAMPLES).also { t ->
            val h = PI.toFloat() * 0.5f / PATCH_SIZE.toFloat()
            for (u in 0 until PATCH_SIZE) {
                for (n in 0 until PATCH_SIZE) {
                    t[u * PATCH_SIZE + n] = cos((2f * n + 1f) * u * h)
                }
            }
        }

    private fun referenceReconstruct(
        coeffs: IntArray,
        quantWBits: Int,
        range: Int,
        dcOffset: Float,
    ): FloatArray {
        val prequant = (quantWBits shr 4) + 2
        val quantize = 1 shl prequant
        val mult = (1f / quantize) * range
        val addval = mult * (1 shl (prequant - 1)) + dcOffset

        val block = FloatArray(PATCH_SAMPLES) { coeffs[TerrainDecoder.copyMatrix[it]] * refDequantize[it] }
        val tmp = FloatArray(PATCH_SAMPLES)
        for (c in 0 until PATCH_SIZE) {
            for (n in 0 until PATCH_SIZE) {
                var total = OO_SQRT2 * block[c]
                for (u in 1 until PATCH_SIZE) {
                    total += block[u * PATCH_SIZE + c] * refCosines[u * PATCH_SIZE + n]
                }
                tmp[PATCH_SIZE * n + c] = total
            }
        }
        val oosob = 2f / PATCH_SIZE.toFloat()
        for (line in 0 until PATCH_SIZE) {
            val ls = line * PATCH_SIZE
            for (n in 0 until PATCH_SIZE) {
                var total = OO_SQRT2 * tmp[ls]
                for (u in 1 until PATCH_SIZE) {
                    total += tmp[ls + u] * refCosines[u * PATCH_SIZE + n]
                }
                block[ls + n] = total * oosob
            }
        }
        return FloatArray(PATCH_SAMPLES) { block[it] * mult + addval }
    }

    private data class RawPatchSpec(
        val px: Int,
        val py: Int,
        val coeffs: IntArray,
        val quantWBits: Int,
        val range: Int,
        val dcOffset: Float,
    )

    private fun encodeRawPatches(specs: List<RawPatchSpec>): ByteArray {
        val w = BitWriter()
        w.bits(HEADER_STRIDE, BITS_16)
        w.bits(PATCH_SIZE, BITS_8)
        w.bits(TerrainDecoder.LAYER_LAND, BITS_8)
        for (spec in specs) {
            val wordBits = (spec.quantWBits and LOW_NIBBLE_MASK) + 2
            w.bits(spec.quantWBits, BITS_8)
            w.float(spec.dcOffset)
            w.bits(spec.range, BITS_16)
            w.bits((spec.py and PATCH_Y_MASK) + (spec.px shl PATCH_X_SHIFT), BITS_10)
            var lastNz = -1
            for (i in PATCH_SAMPLES - 1 downTo 0) {
                if (spec.coeffs[i] != 0) {
                    lastNz = i
                    break
                }
            }
            for (i in 0 until PATCH_SAMPLES) {
                if (i > lastNz) {
                    w.bits(RLE_EOB, 2)
                    break
                }
                val v = spec.coeffs[i]
                if (v == 0) {
                    w.bits(0, 1)
                } else {
                    w.bits(if (v < 0) RLE_NEG else RLE_POS, RLE_VAL_PREFIX_BITS)
                    w.bits(abs(v), wordBits)
                }
            }
        }
        w.bits(END_OF_PATCHES, BITS_8)
        return w.toByteArray()
    }

    @Test
    fun all256BasisImpulsesMatchReferenceWithinEpsilon() {
        val specs = ArrayList<RawPatchSpec>(PATCH_SAMPLES)
        for (k in 0 until PATCH_SAMPLES) {
            val coeffs = IntArray(PATCH_SAMPLES)
            coeffs[k] = if (k % 2 == 0) IMPULSE_MAGNITUDE else -IMPULSE_MAGNITUDE
            specs +=
                RawPatchSpec(
                    px = k % PATCH_SIZE,
                    py = k / PATCH_SIZE,
                    coeffs = coeffs,
                    quantWBits = DEFAULT_QUANT_WBITS,
                    range = DEFAULT_RANGE,
                    dcOffset = DEFAULT_DC_OFFSET,
                )
        }
        val decoded = TerrainDecoder.decode(encodeRawPatches(specs))
        assertEquals(PATCH_SAMPLES, decoded.patches.size)
        for (k in 0 until PATCH_SAMPLES) {
            val spec = specs[k]
            val expected = referenceReconstruct(spec.coeffs, spec.quantWBits, spec.range, spec.dcOffset)
            val actual = decoded.patches[k].heights
            var maxDiff = 0f
            for (i in 0 until PATCH_SAMPLES) {
                maxDiff = maxOf(maxDiff, abs(actual[i] - expected[i]))
            }
            assertTrue("Basis $k maxDiff=$maxDiff exceeded $FLOAT_EPSILON", maxDiff <= FLOAT_EPSILON)
        }
    }

    @Test
    fun mixedDcOnlySparseMediumAndDensePatchesMatchReferenceWithoutScratchLeak() {
        val specs = buildMixedPatchSpecs(Random(SEED_MIXED))
        val decoded = TerrainDecoder.decode(encodeRawPatches(specs))
        assertEquals(specs.size, decoded.patches.size)
        for (idx in specs.indices) {
            val spec = specs[idx]
            val patch = decoded.patches[idx]
            assertEquals(spec.px, patch.x)
            assertEquals(spec.py, patch.y)
            val expected = referenceReconstruct(spec.coeffs, spec.quantWBits, spec.range, spec.dcOffset)
            var maxDiff = 0f
            for (i in 0 until PATCH_SAMPLES) {
                maxDiff = maxOf(maxDiff, abs(patch.heights[i] - expected[i]))
            }
            assertTrue("Patch $idx maxDiff=$maxDiff exceeded $FLOAT_EPSILON", maxDiff <= FLOAT_EPSILON)
        }
    }

    private fun buildMixedPatchSpecs(rng: Random): List<RawPatchSpec> =
        listOf(
            // Fully dense patch first to dirty every scratch entry and column
            randomPatchSpec(rng, 0, 0, density = 1.0, maxCoeffIndex = PATCH_SAMPLES - 1),
            // Zero-coefficient patch (all zeros, immediate EOB)
            RawPatchSpec(1, 0, IntArray(PATCH_SAMPLES), DEFAULT_QUANT_WBITS, DEFAULT_RANGE, 15.25f),
            // DC-only patch (index 0 non-zero only)
            RawPatchSpec(
                2,
                0,
                IntArray(PATCH_SAMPLES).also { it[0] = DC_TEST_VALUE },
                DEFAULT_QUANT_WBITS,
                40,
                12.5f,
            ),
            // Row-0 only patch (triggers rowMask == 1 fast path)
            RawPatchSpec(
                3,
                0,
                IntArray(PATCH_SAMPLES).also {
                    it[TerrainDecoder.copyMatrix[0]] = 18
                    it[TerrainDecoder.copyMatrix[2]] = -9
                    it[TerrainDecoder.copyMatrix[5]] = 4
                },
                DEFAULT_QUANT_WBITS,
                50,
                20f,
            ),
            // Col-0 only patch (triggers colMask == 1 fast path)
            RawPatchSpec(
                4,
                0,
                IntArray(PATCH_SAMPLES).also {
                    it[TerrainDecoder.copyMatrix[0]] = 12
                    it[TerrainDecoder.copyMatrix[1 * PATCH_SIZE]] = 7
                    it[TerrainDecoder.copyMatrix[4 * PATCH_SIZE]] = -5
                },
                DEFAULT_QUANT_WBITS,
                60,
                10f,
            ),
            // Even-only rows and columns (triggers oddNonZero == false fast paths)
            RawPatchSpec(
                5,
                0,
                IntArray(PATCH_SAMPLES).also {
                    it[TerrainDecoder.copyMatrix[0]] = 20
                    it[TerrainDecoder.copyMatrix[2 * PATCH_SIZE + 2]] = -11
                    it[TerrainDecoder.copyMatrix[4 * PATCH_SIZE + 6]] = 8
                },
                DEFAULT_QUANT_WBITS,
                55,
                18f,
            ),
            // Sparse patch
            randomPatchSpec(rng, 6, 0, density = 0.25, maxCoeffIndex = SPARSE_MAX_IDX),
            // Medium patch
            randomPatchSpec(rng, 7, 0, density = 0.6, maxCoeffIndex = MEDIUM_MAX_IDX),
            // Dense patch again
            randomPatchSpec(rng, 8, 0, density = 0.95, maxCoeffIndex = PATCH_SAMPLES - 1),
            // Sparse patch after dense to catch stale tail or column clearing bugs
            randomPatchSpec(rng, 9, 0, density = 0.2, maxCoeffIndex = SPARSE_MAX_IDX),
        )

    @Test
    fun bitReaderMatchesBitWriterAcrossAllWidths1To32AndByteBoundaries() {
        val rng = Random(SEED_BIT_READER)
        val widths = mutableListOf<Int>()
        val values = mutableListOf<Long>()
        val writer = BitWriter()

        // Exhaustive widths 1..32 at multiple alignments
        repeat(BIT_TEST_ROUNDS) {
            for (width in 1..BITS_32) {
                val mask = if (width == BITS_32) FULL_32_MASK else (1L shl width) - 1L
                val value = rng.nextLong() and mask
                widths += width
                values += value
                writer.bits(value, width)
            }
        }

        val bytes = writer.toByteArray()
        val reader = BitReader(bytes)
        var totalBitsRead = 0
        for (i in widths.indices) {
            assertEquals("position before read $i", totalBitsRead / BITS_8, reader.position)
            val actual = reader.bits(widths[i])
            assertEquals("mismatch at index $i (width=${widths[i]})", values[i], actual)
            totalBitsRead += widths[i]
            assertEquals("position after read $i", totalBitsRead / BITS_8, reader.position)
        }
    }

    @Test
    fun bitReaderSupportsNonZeroStartOffsetAndExactUnderflowErrors() {
        val writer = BitWriter()
        writer.bits(PREFIX_BYTE_1, BITS_8)
        writer.bits(PREFIX_BYTE_2, BITS_8)
        writer.bits(TEST_21_BIT_VALUE, BITS_21)
        val bytes = writer.toByteArray()

        val reader = BitReader(bytes, bytePos = 2)
        assertEquals(2, reader.position)
        assertEquals(TEST_21_BIT_VALUE, reader.bits(BITS_21))

        // Invalid bit counts
        assertThrows(IllegalArgumentException::class.java) { BitReader(bytes).bits(0) }
        assertThrows(IllegalArgumentException::class.java) { BitReader(bytes).bits(BITS_32 + 1) }

        // Empty buffer underflow
        assertThrows(IllegalArgumentException::class.java) { BitReader(ByteArray(0)).bits(1) }

        // Exact boundary + 1 bit underflow
        val twoBytes = byteArrayOf(0x55, 0xAA.toByte())
        val exactReader = BitReader(twoBytes)
        assertEquals(0xAA55L, exactReader.bits(BITS_16))
        assertThrows(IllegalArgumentException::class.java) { exactReader.bits(1) }

        // Mid-multi-byte underflow (only 12 bits left, asking for 13)
        val partialReader = BitReader(twoBytes)
        assertEquals(0x5L, partialReader.bits(BITS_4))
        assertThrows(IllegalArgumentException::class.java) { partialReader.bits(BITS_13) }
    }

    @Test
    fun concurrentDecodeCallsAreDeterministicAndThreadSafe() {
        val rng = Random(SEED_CONCURRENT)
        val payloads =
            List(CONCURRENT_PAYLOADS) { p ->
                val specs =
                    List(PATCH_SIZE) { i ->
                        randomPatchSpec(rng, i, p % PATCH_SIZE, density = 0.7, maxCoeffIndex = MEDIUM_MAX_IDX)
                    }
                encodeRawPatches(specs)
            }
        val expected = payloads.map { TerrainDecoder.decode(it) }

        val pool = Executors.newFixedThreadPool(CONCURRENT_THREADS)
        try {
            val tasks =
                List(CONCURRENT_THREADS) { tid ->
                    Callable {
                        for (iter in 0 until CONCURRENT_ITERS) {
                            val idx = (tid + iter) % payloads.size
                            val actual = TerrainDecoder.decode(payloads[idx])
                            val ref = expected[idx]
                            assertEquals(ref.patches.size, actual.patches.size)
                            for (p in ref.patches.indices) {
                                assertEquals(ref.patches[p].x, actual.patches[p].x)
                                assertEquals(ref.patches[p].y, actual.patches[p].y)
                                assertArrayEquals(ref.patches[p].heights, actual.patches[p].heights, 0f)
                            }
                        }
                    }
                }
            val futures = pool.invokeAll(tasks)
            for (f in futures) f.get()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun randomPatchSpec(
        rng: Random,
        px: Int,
        py: Int,
        density: Double,
        maxCoeffIndex: Int,
    ): RawPatchSpec {
        val coeffs = IntArray(PATCH_SAMPLES)
        val unzigzag =
            IntArray(PATCH_SAMPLES).also { inv ->
                for (i in 0 until PATCH_SAMPLES) inv[TerrainDecoder.copyMatrix[i]] = i
            }
        coeffs[0] = rng.nextInt(-COEFF_BOUND, COEFF_BOUND)
        for (i in 1..maxCoeffIndex) {
            if (rng.nextDouble() < density) {
                val bound = maxOf(2, (COEFF_BOUND / refDequantize[unzigzag[i]]).toInt() + 1)
                coeffs[i] = rng.nextInt(-bound, bound)
            }
        }
        return RawPatchSpec(
            px = px,
            py = py,
            coeffs = coeffs,
            quantWBits = DEFAULT_QUANT_WBITS,
            range = DEFAULT_RANGE,
            dcOffset = DEFAULT_DC_OFFSET,
        )
    }

    private companion object {
        private const val PATCH_SIZE = 16
        private const val PATCH_SAMPLES = 256
        private const val OO_SQRT2 = 0.7071067811865475f
        private const val FLOAT_EPSILON = 1e-4f
        private const val HEADER_STRIDE = 264
        private const val END_OF_PATCHES = 97
        private const val DEFAULT_QUANT_WBITS = 0x86 // prequant=10, wordBits=8
        private const val DEFAULT_RANGE = 64
        private const val DEFAULT_DC_OFFSET = 22.5f
        private const val IMPULSE_MAGNITUDE = 40
        private const val DC_TEST_VALUE = 35
        private const val COEFF_BOUND = 60
        private const val SPARSE_MAX_IDX = 20
        private const val MEDIUM_MAX_IDX = 96
        private const val LOW_NIBBLE_MASK = 0x0F
        private const val PATCH_Y_MASK = 0x1F
        private const val PATCH_X_SHIFT = 5
        private const val RLE_EOB = 2
        private const val RLE_POS = 6
        private const val RLE_NEG = 7
        private const val RLE_VAL_PREFIX_BITS = 3
        private const val BITS_4 = 4
        private const val BITS_8 = 8
        private const val BITS_10 = 10
        private const val BITS_13 = 13
        private const val BITS_16 = 16
        private const val BITS_21 = 21
        private const val BITS_32 = 32
        private const val FULL_32_MASK = 0xFFFFFFFFL
        private const val BIT_TEST_ROUNDS = 8
        private const val PREFIX_BYTE_1 = 0xDE
        private const val PREFIX_BYTE_2 = 0xAD
        private const val TEST_21_BIT_VALUE = 0x1A5C3BL
        private const val SEED_MIXED = 12345
        private const val SEED_BIT_READER = 67890
        private const val SEED_CONCURRENT = 24680
        private const val CONCURRENT_PAYLOADS = 4
        private const val CONCURRENT_THREADS = 8
        private const val CONCURRENT_ITERS = 25
    }
}
