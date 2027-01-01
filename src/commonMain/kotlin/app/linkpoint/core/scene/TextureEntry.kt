package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.math.PI

/** Appearance of one prim face, from the TextureEntry block. */
data class FaceAppearance(
    val textureId: Uuid,
    /** RGBA, each 0..1. */
    val color: FloatArray,
    val repeatU: Float,
    val repeatV: Float,
    val glow: Float,
    val offsetU: Float = 0f,
    val offsetV: Float = 0f,
    val rotation: Float = 0f,
    /** The face is drawn without lighting. */
    val fullbright: Boolean = false,
    /** The texture-entry bump value (material byte, low 5 bits, BUMP_MASK 0x1F); any non-zero value sets the ARC bump multiplier. */
    val bump: Int = 0,
    /** The texture-entry shiny value (material byte, top 2 bits, SHINY_MASK 0xC0); any non-zero value sets the ARC shiny multiplier. */
    val shiny: Int = 0,
    /** The face carries media (texture-entry media byte, bit 0x01); each media face adds 1500 to the ARC. */
    val hasMedia: Boolean = false,
    /** The texture-entry texgen value (media byte, bits 1-2, TEX_MAP_MASK 0x06); any non-zero value sets the ARC planar multiplier. */
    val texGen: Int = 0,
) {
    override fun equals(other: Any?) =
        other is FaceAppearance &&
            textureId == other.textureId &&
            color.contentEquals(other.color) &&
            repeatU == other.repeatU &&
            repeatV == other.repeatV &&
            glow == other.glow &&
            offsetU == other.offsetU &&
            offsetV == other.offsetV &&
            rotation == other.rotation &&
            fullbright == other.fullbright &&
            bump == other.bump &&
            shiny == other.shiny &&
            hasMedia == other.hasMedia &&
            texGen == other.texGen

    override fun hashCode() =
        ((textureId.hashCode() * 31 + color.contentHashCode()) * 31 + repeatU.hashCode()) * 31 + offsetU.hashCode() +
            (if (fullbright) 1 else 0)

    /** True when the face has a texture that must be fetched (not the null id and not the viewer's blank white texture). */
    val hasTexture: Boolean get() = textureId != NULL_ID && textureId != BLANK_ID

    companion object {
        val NULL_ID = Uuid.ZERO

        /** The grid's built-in plain white texture. */
        val BLANK_ID: Uuid = Uuid.fromString("5748decc-f629-461c-9a36-a35a221fe21f")
    }
}

/** The per-face colours and texture ids of an object. Faces without an exception use [default]. */
class TextureEntry(
    val default: FaceAppearance,
    private val faces: Map<Int, FaceAppearance>,
) {
    fun face(i: Int): FaceAppearance = faces[i] ?: default

    val explicitFaces: Set<Int> get() = faces.keys

    companion object {
        private const val MIN_LENGTH = 16
        private const val UUID_SIZE = 16
        private const val COLOR_SIZE = 4
        private const val FLOAT_SIZE = 4
        private const val SHORT_SIZE = 2
        private const val BYTE_SIZE = 1
        private const val FULLBRIGHT_MASK = 0x20
        private const val BUMP_MASK = 0x1F
        private const val SHINY_MASK = 0xC0
        private const val SHINY_SHIFT = 6
        private const val MEDIA_MASK = 0x01
        private const val TEXGEN_MASK = 0x06
        private const val TEXGEN_SHIFT = 1

        private val READ_UUID: (ByteArray, Int) -> Uuid = TextureEntryBinary::uuidAt
        private val READ_COLOR: (ByteArray, Int) -> FloatArray = TextureEntryBinary::colorAt
        private val READ_FLOAT: (ByteArray, Int) -> Float = TextureEntryBinary::floatAt
        private val READ_OFFSET: (ByteArray, Int) -> Float = TextureEntryBinary::offsetAt
        private val READ_ROTATION: (ByteArray, Int) -> Float = TextureEntryBinary::rotationAt
        private val READ_BYTE: (ByteArray, Int) -> Int = TextureEntryBinary::byteAt
        private val READ_GLOW: (ByteArray, Int) -> Float = TextureEntryBinary::glowAt

        private class ParseState(
            val data: ByteArray,
            var pos: Int,
            val end: Int,
        ) {
            var faceMask: Long = 0L
            var highFaces: HashSet<Int>? = null
            var lastBits: Long = 0L
            var lastByteCount: Int = 0

            fun more(): Boolean = pos < end

            fun requireBytes(size: Int) {
                require(pos + size <= end) { TRUNCATED_MSG }
            }

            fun <T> readDefault(
                size: Int,
                read: (ByteArray, Int) -> T,
            ): T {
                requireBytes(size)
                val value = read(data, pos)
                pos += size
                return value
            }

            fun readDefaultFloat(
                size: Int,
                read: (ByteArray, Int) -> Float,
            ): Float {
                requireBytes(size)
                val value = read(data, pos)
                pos += size
                return value
            }

            fun readDefaultByte(): Int {
                requireBytes(BYTE_SIZE)
                val value = TextureEntryBinary.byteAt(data, pos)
                pos += BYTE_SIZE
                return value
            }

            fun <T> readOverrides(
                size: Int,
                read: (ByteArray, Int) -> T,
            ): HashMap<Int, T>? =
                when {
                    pos >= end -> null
                    data[pos].toInt() == 0 -> {
                        pos++
                        null
                    }
                    else -> readOverridesSlow(size, read)
                }

            private fun readBitfieldHeader(): Int {
                val bitfieldStart = pos
                var bits = 0L
                var byteCount = 0
                var b = 0
                var truncated = false
                do {
                    if (pos >= end) {
                        truncated = true
                        break
                    }
                    b = data[pos++].toInt() and BYTE_MASK
                    if (byteCount < MAX_FAST_BITFIELD_BYTES) {
                        bits = (bits shl BITFIELD_BITS_PER_BYTE) or (b and BITFIELD_DATA_MASK).toLong()
                    }
                    byteCount++
                } while ((b and BITFIELD_CONT_MASK) != 0)
                lastBits = bits
                lastByteCount = byteCount
                return if (truncated) -1 else bitfieldStart
            }

            private fun <T> readOverridesSlow(
                size: Int,
                read: (ByteArray, Int) -> T,
            ): HashMap<Int, T>? {
                var map: HashMap<Int, T>? = null
                var done = false
                while (pos < end && !done) {
                    val bitfieldStart = readBitfieldHeader()
                    if (bitfieldStart < 0) {
                        done = true
                    } else if (lastByteCount <= MAX_FAST_BITFIELD_BYTES) {
                        if (lastBits == 0L) {
                            done = true
                        } else {
                            val value = readDefault(size, read)
                            val target = map ?: HashMap<Int, T>(INITIAL_OVERRIDE_CAPACITY).also { map = it }
                            recordFastBits(lastBits, value, target)
                        }
                    } else {
                        val bitfieldEnd = pos
                        if (!TextureEntryBinary.hasWideBitfieldBits(data, bitfieldStart, bitfieldEnd)) {
                            done = true
                        } else {
                            val value = readDefault(size, read)
                            val target = map ?: HashMap<Int, T>(INITIAL_OVERRIDE_CAPACITY).also { map = it }
                            recordWideBits(bitfieldStart, bitfieldEnd, value, target)
                        }
                    }
                }
                return map
            }

            private fun <T> recordFastBits(
                bits: Long,
                value: T,
                target: HashMap<Int, T>,
            ) {
                faceMask = faceMask or bits
                var rem = bits
                while (rem != 0L) {
                    val face = rem.countTrailingZeroBits()
                    target[face] = value
                    rem = rem and (rem - 1L)
                }
            }

            private fun <T> recordWideBits(
                bitfieldStart: Int,
                bitfieldEnd: Int,
                value: T,
                target: HashMap<Int, T>,
            ) {
                val byteCount = bitfieldEnd - bitfieldStart
                for (k in 0 until byteCount) {
                    var group = data[bitfieldEnd - 1 - k].toInt() and BITFIELD_DATA_MASK
                    val baseFace = k * BITFIELD_BITS_PER_BYTE
                    while (group != 0) {
                        val bit = group.countTrailingZeroBits()
                        val face = baseFace + bit
                        target[face] = value
                        if (face < BITMASK_CAPACITY) {
                            faceMask = faceMask or (1L shl face)
                        } else {
                            val high = highFaces ?: HashSet<Int>().also { highFaces = it }
                            high.add(face)
                        }
                        group = group and (group - 1)
                    }
                }
            }
        }

        /** Returns null when the block is too short to hold a texture entry (some updates send none). */
        fun parse(
            data: ByteArray,
            start: Int = 0,
            length: Int = data.size - start,
        ): TextureEntry? = if (length < MIN_LENGTH) null else parseNonEmpty(ParseState(data, start, start + length))

        private fun parseNonEmpty(state: ParseState): TextureEntry {
            val defTex = state.readDefault(UUID_SIZE, READ_UUID)
            val texOverrides = state.readOverrides(UUID_SIZE, READ_UUID)
            // Colours are stored inverted: 255 means 0.
            val defColor = state.readDefault(COLOR_SIZE, READ_COLOR)
            val colorOverrides = state.readOverrides(COLOR_SIZE, READ_COLOR)
            val defRepU = state.readDefaultFloat(FLOAT_SIZE, READ_FLOAT)
            val repUOverrides = state.readOverrides(FLOAT_SIZE, READ_FLOAT)
            val defRepV = state.readDefaultFloat(FLOAT_SIZE, READ_FLOAT)
            val repVOverrides = state.readOverrides(FLOAT_SIZE, READ_FLOAT)
            val defOffU = state.readDefaultFloat(SHORT_SIZE, READ_OFFSET)
            val offUOverrides = state.readOverrides(SHORT_SIZE, READ_OFFSET)
            val defOffV = state.readDefaultFloat(SHORT_SIZE, READ_OFFSET)
            val offVOverrides = state.readOverrides(SHORT_SIZE, READ_OFFSET)
            val defRot = state.readDefaultFloat(SHORT_SIZE, READ_ROTATION)
            val rotOverrides = state.readOverrides(SHORT_SIZE, READ_ROTATION)
            val defMat = state.readDefaultByte() // bit 0x20: fullbright
            val matOverrides = state.readOverrides(BYTE_SIZE, READ_BYTE)
            // The media byte was parsed and discarded here until U-57: its
            // low bit is the media flag and bits 1-2 are texgen, both of
            // which the ARC face loop reads (lltextureentry.cpp
            // `setMediaTexGen`).
            val defMedia = state.readDefaultByte()
            val mediaOverrides = state.readOverrides(BYTE_SIZE, READ_BYTE)
            val defGlow = if (state.more()) state.readDefaultFloat(BYTE_SIZE, READ_GLOW) else 0f
            val glowOverrides = if (state.more()) state.readOverrides(BYTE_SIZE, READ_GLOW) else null

            val default =
                FaceAppearance(
                    defTex,
                    defColor,
                    defRepU,
                    defRepV,
                    defGlow,
                    defOffU,
                    defOffV,
                    defRot,
                    (defMat and FULLBRIGHT_MASK) != 0,
                    defMat and BUMP_MASK,
                    (defMat and SHINY_MASK) shr SHINY_SHIFT,
                    (defMedia and MEDIA_MASK) != 0,
                    (defMedia and TEXGEN_MASK) shr TEXGEN_SHIFT,
                )

            if (state.faceMask == 0L && state.highFaces == null) return TextureEntry(default, emptyMap())
            return buildTextureEntry(default, state.faceMask, state.highFaces) { f ->
                val mat = matOverrides.orDefault(f, defMat)
                val media = mediaOverrides.orDefault(f, defMedia)
                FaceAppearance(
                    texOverrides.orDefault(f, defTex),
                    colorOverrides.orDefault(f, defColor),
                    repUOverrides.orDefault(f, defRepU),
                    repVOverrides.orDefault(f, defRepV),
                    glowOverrides.orDefault(f, defGlow),
                    offUOverrides.orDefault(f, defOffU),
                    offVOverrides.orDefault(f, defOffV),
                    rotOverrides.orDefault(f, defRot),
                    (mat and FULLBRIGHT_MASK) != 0,
                    mat and BUMP_MASK,
                    (mat and SHINY_MASK) shr SHINY_SHIFT,
                    (media and MEDIA_MASK) != 0,
                    (media and TEXGEN_MASK) shr TEXGEN_SHIFT,
                )
            }
        }
    }
}

private const val UUID_HALF_BYTES = 8
private const val UUID_TOTAL_BYTES = 16
private const val COLOR_CHANNELS = 4
private const val FLOAT_BYTE_2 = 2
private const val FLOAT_BYTE_3 = 3
private const val BYTE_MASK = 0xFF
private const val BITFIELD_DATA_MASK = 0x7F
private const val BITFIELD_CONT_MASK = 0x80
private const val BITFIELD_BITS_PER_BYTE = 7
private const val MAX_FAST_BITFIELD_BYTES = 9
private const val BITMASK_CAPACITY = 64
private const val SHIFT_8 = 8
private const val SHIFT_16 = 16
private const val SHIFT_24 = 24
private const val COLOR_MAX = 255
private const val COLOR_SCALE = 255f
private const val OFFSET_SCALE = 32767f
private const val ROTATION_SCALE = 32768f
private const val TWO_PI = 2f * PI.toFloat()
private const val LOAD_FACTOR_NUMERATOR = 4
private const val LOAD_FACTOR_DENOMINATOR = 3
private const val INITIAL_OVERRIDE_CAPACITY = 8
private const val TRUNCATED_MSG = "Truncated texture entry"

private fun <T> Map<Int, T>?.orDefault(
    face: Int,
    default: T,
): T = this?.get(face) ?: default

private fun buildTextureEntry(
    default: FaceAppearance,
    faceMask: Long,
    highFaces: HashSet<Int>?,
    appearanceFor: (Int) -> FaceAppearance,
): TextureEntry {
    val totalFaces = faceMask.countOneBits() + (highFaces?.size ?: 0)
    val capacity = (totalFaces * LOAD_FACTOR_NUMERATOR) / LOAD_FACTOR_DENOMINATOR + 1
    val faces = LinkedHashMap<Int, FaceAppearance>(capacity)
    var rem = faceMask
    while (rem != 0L) {
        val f = rem.countTrailingZeroBits()
        faces[f] = appearanceFor(f)
        rem = rem and (rem - 1L)
    }
    if (highFaces != null) {
        val ordered = if (highFaces.size > 1) highFaces.sorted() else highFaces
        for (f in ordered) faces[f] = appearanceFor(f)
    }
    return TextureEntry(default, faces)
}

private object TextureEntryBinary {
    fun hasWideBitfieldBits(
        data: ByteArray,
        start: Int,
        end: Int,
    ): Boolean {
        for (i in start until end) {
            if ((data[i].toInt() and BITFIELD_DATA_MASK) != 0) return true
        }
        return false
    }

    fun uuidAt(
        data: ByteArray,
        p: Int,
    ): Uuid {
        var msb = 0L
        var lsb = 0L
        for (i in 0 until UUID_HALF_BYTES) {
            msb = (msb shl SHIFT_8) or (data[p + i].toLong() and BYTE_MASK.toLong())
        }
        for (i in UUID_HALF_BYTES until UUID_TOTAL_BYTES) {
            lsb = (lsb shl SHIFT_8) or (data[p + i].toLong() and BYTE_MASK.toLong())
        }
        return Uuid(msb, lsb)
    }

    fun colorAt(
        data: ByteArray,
        p: Int,
    ): FloatArray = FloatArray(COLOR_CHANNELS) { i -> (COLOR_MAX - (data[p + i].toInt() and BYTE_MASK)) / COLOR_SCALE }

    fun floatAt(
        data: ByteArray,
        p: Int,
    ): Float =
        Float.fromBits(
            (data[p].toInt() and BYTE_MASK) or
                ((data[p + 1].toInt() and BYTE_MASK) shl SHIFT_8) or
                ((data[p + FLOAT_BYTE_2].toInt() and BYTE_MASK) shl SHIFT_16) or
                ((data[p + FLOAT_BYTE_3].toInt() and BYTE_MASK) shl SHIFT_24),
        )

    fun offsetAt(
        data: ByteArray,
        p: Int,
    ): Float {
        val s16 = ((data[p].toInt() and BYTE_MASK) or (data[p + 1].toInt() shl SHIFT_8)).toShort().toInt()
        return s16 / OFFSET_SCALE
    }

    fun rotationAt(
        data: ByteArray,
        p: Int,
    ): Float {
        val u16 = (data[p].toInt() and BYTE_MASK) or ((data[p + 1].toInt() and BYTE_MASK) shl SHIFT_8)
        return u16 / ROTATION_SCALE * TWO_PI
    }

    fun byteAt(
        data: ByteArray,
        p: Int,
    ): Int = data[p].toInt() and BYTE_MASK

    fun glowAt(
        data: ByteArray,
        p: Int,
    ): Float = (data[p].toInt() and BYTE_MASK) / COLOR_SCALE
}
