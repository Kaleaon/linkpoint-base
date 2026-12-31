package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * Seam #7 (docs/DATETIME-SEAM-DESIGN.md §4 rule 5): the monotonic seed
 * origin — one process-wide mark; a default seed is the monotonic
 * nanoseconds elapsed since it, which is `System.nanoTime()`'s
 * semantics. (A mark created at the call site would read ~0 elapsed
 * and hand every emitter nearly the same seed.)
 */
private val seedOrigin = TimeSource.Monotonic.markNow()

/**
 * A prim's particle system (the PSBlock of an object update), decoded —
 * the core's equivalent of the official viewer's `LLPartSysData` +
 * `LLPartData` (indra/llmessage/llpartdata.h, fetched 2026-11-29;
 * the `openmetaversefoundation/libopenmetaverse` successor repo's
 * `Primitive.ParticleSystem` agrees field for field).
 *
 * Two wire forms exist. The legacy form is a bare 68-byte system block
 * followed by the 18-byte particle-data block (86 bytes total). The
 * extended form prefixes the system block with its size (68) and the
 * particle-data block with its size (18, +2 when glow values follow,
 * +2 when blend functions follow — the sizes the DATA_GLOW / DATA_BLEND
 * data flags announce), for at most 98 bytes total.
 */
data class ParticleParams(
    val partFlags: Long,
    val pattern: Int,
    val maxAge: Float,
    val startAge: Float,
    val innerAngle: Float,
    val outerAngle: Float,
    val burstRate: Float,
    val burstRadius: Float,
    val burstSpeedMin: Float,
    val burstSpeedMax: Float,
    val burstPartCount: Int,
    val angularVelocity: Vec3,
    val partAcceleration: Vec3,
    val textureId: Uuid,
    val targetId: Uuid,
    val dataFlags: Long,
    val partMaxAge: Float,
    val startColor: FloatArray,
    val endColor: FloatArray,
    val startScaleX: Float,
    val startScaleY: Float,
    val endScaleX: Float,
    val endScaleY: Float,
    val startGlow: Float = 0f,
    val endGlow: Float = 0f,
    /** The block's CRC. The viewer treats a system whose CRC is zero as no system at all. */
    val crc: Long = 0,
    /** Blend function for the particle's colour (an LL_PART_BF_* value); [BLEND_SOURCE_ALPHA] unless the block carried blend data. */
    val blendFuncSource: Int = BLEND_SOURCE_ALPHA,
    /** Blend function for the background the particle is drawn over; [BLEND_ONE_MINUS_SOURCE_ALPHA] unless the block carried blend data. */
    val blendFuncDest: Int = BLEND_ONE_MINUS_SOURCE_ALPHA,
) {
    // Source flags (LLPartSysData's masks).
    val objectRelative get() = partFlags and 0x01L != 0L

    /** Angles use the 'correct' interpretation; without it the viewer applies a deprecated extra tilt (see [ParticleEmitter]). */
    val useNewAngle get() = partFlags and 0x02L != 0L

    // Particle data flags (LLPartData's masks).
    val interpColor get() = dataFlags and 0x001L != 0L
    val interpScale get() = dataFlags and 0x002L != 0L
    val bounce get() = dataFlags and 0x004L != 0L
    val wind get() = dataFlags and 0x008L != 0L
    val followSrc get() = dataFlags and 0x010L != 0L
    val followVelocity get() = dataFlags and 0x020L != 0L
    val targetPos get() = dataFlags and 0x040L != 0L
    val targetLinear get() = dataFlags and 0x080L != 0L
    val emissive get() = dataFlags and 0x100L != 0L
    val beam get() = dataFlags and 0x200L != 0L
    val ribbon get() = dataFlags and 0x400L != 0L
    val hasGlowData get() = dataFlags and 0x10000L != 0L
    val hasBlendData get() = dataFlags and 0x20000L != 0L

    /** A CRC of zero marks the null particle system (LLPartSysData::isNullPS): the object emits nothing. */
    val isNull get() = crc == 0L

    // The generated data-class equals would compare the colour arrays by
    // reference; consumers (ParticleScene) need value equality to spot a
    // changed system, so both are spelled out over every field.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParticleParams) return false
        return partFlags == other.partFlags &&
            pattern == other.pattern &&
            maxAge == other.maxAge &&
            startAge == other.startAge &&
            innerAngle == other.innerAngle &&
            outerAngle == other.outerAngle &&
            burstRate == other.burstRate &&
            burstRadius == other.burstRadius &&
            burstSpeedMin == other.burstSpeedMin &&
            burstSpeedMax == other.burstSpeedMax &&
            burstPartCount == other.burstPartCount &&
            angularVelocity == other.angularVelocity &&
            partAcceleration == other.partAcceleration &&
            textureId == other.textureId &&
            targetId == other.targetId &&
            dataFlags == other.dataFlags &&
            partMaxAge == other.partMaxAge &&
            startColor.contentEquals(other.startColor) &&
            endColor.contentEquals(other.endColor) &&
            startScaleX == other.startScaleX &&
            startScaleY == other.startScaleY &&
            endScaleX == other.endScaleX &&
            endScaleY == other.endScaleY &&
            startGlow == other.startGlow &&
            endGlow == other.endGlow &&
            crc == other.crc &&
            blendFuncSource == other.blendFuncSource &&
            blendFuncDest == other.blendFuncDest
    }

    override fun hashCode(): Int {
        var r = partFlags.hashCode()
        r = 31 * r + pattern
        r = 31 * r + maxAge.hashCode()
        r = 31 * r + startAge.hashCode()
        r = 31 * r + innerAngle.hashCode()
        r = 31 * r + outerAngle.hashCode()
        r = 31 * r + burstRate.hashCode()
        r = 31 * r + burstRadius.hashCode()
        r = 31 * r + burstSpeedMin.hashCode()
        r = 31 * r + burstSpeedMax.hashCode()
        r = 31 * r + burstPartCount
        r = 31 * r + angularVelocity.hashCode()
        r = 31 * r + partAcceleration.hashCode()
        r = 31 * r + textureId.hashCode()
        r = 31 * r + targetId.hashCode()
        r = 31 * r + dataFlags.hashCode()
        r = 31 * r + partMaxAge.hashCode()
        r = 31 * r + startColor.contentHashCode()
        r = 31 * r + endColor.contentHashCode()
        r = 31 * r + startScaleX.hashCode()
        r = 31 * r + startScaleY.hashCode()
        r = 31 * r + endScaleX.hashCode()
        r = 31 * r + endScaleY.hashCode()
        r = 31 * r + startGlow.hashCode()
        r = 31 * r + endGlow.hashCode()
        r = 31 * r + crc.hashCode()
        r = 31 * r + blendFuncSource
        r = 31 * r + blendFuncDest
        return r
    }

    /**
     * Pack back into the wire form: the legacy 86 bytes when neither
     * glow nor a non-default blend pair is in play, the extended form
     * otherwise (the same choice LibreMetaverse's GetBytes makes). The
     * DATA_GLOW / DATA_BLEND flags are set from the values, as
     * LibreMetaverse's GetBytes sets them — the viewer declares
     * LLPartData::pack but never defines it, so there is no viewer
     * packer to match.
     */
    fun pack(): ByteArray {
        val glow = startGlow > 0f || endGlow > 0f
        val blend = blendFuncSource != BLEND_SOURCE_ALPHA || blendFuncDest != BLEND_ONE_MINUS_SOURCE_ALPHA
        var flags = dataFlags
        if (glow) flags = flags or DATA_GLOW else flags = flags and DATA_GLOW.inv()
        if (blend) flags = flags or DATA_BLEND else flags = flags and DATA_BLEND.inv()
        val partSize = PART_DATA_SIZE + (if (glow) 2 else 0) + (if (blend) 2 else 0)
        val extended = glow || blend
        val out = ByteArray(if (extended) 4 + SYS_SIZE + 4 + partSize else LEGACY_SIZE)
        val w = Writer(out)
        if (extended) w.s32(SYS_SIZE)
        w.u32(crc)
        w.u32(partFlags)
        w.u8(pattern)
        w.fixed(maxAge, false, 8, 8)
        w.fixed(startAge, false, 8, 8)
        w.fixed(innerAngle, false, 3, 5)
        w.fixed(outerAngle, false, 3, 5)
        w.fixed(burstRate, false, 8, 8)
        w.fixed(burstRadius, false, 8, 8)
        w.fixed(burstSpeedMin, false, 8, 8)
        w.fixed(burstSpeedMax, false, 8, 8)
        w.u8(burstPartCount)
        w.fixed(angularVelocity.x, true, 8, 7)
        w.fixed(angularVelocity.y, true, 8, 7)
        w.fixed(angularVelocity.z, true, 8, 7)
        w.fixed(partAcceleration.x, true, 8, 7)
        w.fixed(partAcceleration.y, true, 8, 7)
        w.fixed(partAcceleration.z, true, 8, 7)
        w.uuid(textureId)
        w.uuid(targetId)
        if (extended) w.s32(partSize)
        w.u32(flags)
        w.fixed(partMaxAge, false, 8, 8)
        for (i in 0 until 4) w.u8(startColor[i].toU8())
        for (i in 0 until 4) w.u8(endColor[i].toU8())
        w.fixed(startScaleX, false, 3, 5)
        w.fixed(startScaleY, false, 3, 5)
        w.fixed(endScaleX, false, 3, 5)
        w.fixed(endScaleY, false, 3, 5)
        if (glow) {
            w.u8(startGlow.toU8())
            w.u8(endGlow.toU8())
        }
        if (blend) {
            w.u8(blendFuncSource)
            w.u8(blendFuncDest)
        }
        return out
    }

    companion object {
        const val SYS_SIZE = 68
        const val PART_DATA_SIZE = 18
        const val LEGACY_SIZE = 86
        const val MAX_SIZE = 98
        const val PATTERN_DROP = 0x01
        const val PATTERN_EXPLODE = 0x02
        const val PATTERN_ANGLE = 0x04
        const val PATTERN_ANGLE_CONE = 0x08
        const val PATTERN_ANGLE_CONE_EMPTY = 0x10

        // Data-flag bits that live above the per-particle masks.
        const val DATA_GLOW = 0x10000L
        const val DATA_BLEND = 0x20000L

        // LLPartData's blend functions (the two the viewer marks
        // UNSUPPORTED — dest alpha, one-minus-dest alpha — never appear
        // as defaults and are passed through untouched when read).
        const val BLEND_ONE = 0
        const val BLEND_ZERO = 1
        const val BLEND_DEST_COLOR = 2
        const val BLEND_SOURCE_COLOR = 3
        const val BLEND_ONE_MINUS_DEST_COLOR = 4
        const val BLEND_ONE_MINUS_SOURCE_COLOR = 5
        const val BLEND_SOURCE_ALPHA = 7
        const val BLEND_ONE_MINUS_SOURCE_ALPHA = 9

        private class ExtendedPartExtras(
            val startGlow: Float,
            val endGlow: Float,
            val blendFuncSource: Int,
            val blendFuncDest: Int,
        )

        /** Decode a PSBlock. Returns null for an empty, oversized or malformed block. */
        fun parse(
            data: ByteArray,
            start: Int = 0,
            end: Int = data.size,
        ): ParticleParams? {
            val size = end - start
            if (size < LEGACY_SIZE || size > MAX_SIZE) return null
            return try {
                parseValidBlock(Cursor(data, start, end), size)
            } catch (_: IndexOutOfBoundsException) {
                null
            }
        }

        private class SysHeader(
            c: Cursor,
        ) {
            val crc: Long = c.u32()
            val partFlags: Long = c.u32()
            val pattern: Int = c.u8()
            val maxAge: Float = c.fixed(false, 8, 8)
            val startAge: Float = c.fixed(false, 8, 8)
            val inner: Float = c.fixed(false, 3, 5)
            val outer: Float = c.fixed(false, 3, 5)
            val rate: Float = c.fixed(false, 8, 8)
            val radius: Float = c.fixed(false, 8, 8)
            val smin: Float = c.fixed(false, 8, 8)
            val smax: Float = c.fixed(false, 8, 8)
            val count: Int = c.u8()
            val av: Vec3 = Vec3(c.fixed(true, 8, 7), c.fixed(true, 8, 7), c.fixed(true, 8, 7))
            val acc: Vec3 = Vec3(c.fixed(true, 8, 7), c.fixed(true, 8, 7), c.fixed(true, 8, 7))
            val tex: Uuid = c.uuid()
            val target: Uuid = c.uuid()
        }

        private fun parseValidBlock(
            c: Cursor,
            size: Int,
        ): ParticleParams? {
            val extended = size > LEGACY_SIZE
            val validSysHeader = !extended || c.s32() == SYS_SIZE
            val sys = if (validSysHeader) SysHeader(c) else null
            val partSize = if (sys != null) readPartSize(c, size, extended) else null
            return if (sys != null && partSize != null) {
                readPartData(c, sys, partSize, extended)
            } else {
                null
            }
        }

        private fun readPartData(
            c: Cursor,
            sys: SysHeader,
            partSize: Int,
            extended: Boolean,
        ): ParticleParams? {
            val dataFlags = c.u32()
            val partMax = c.fixed(false, 8, 8)
            val sc = FloatArray(4) { c.u8() / 255f }
            val ec = FloatArray(4) { c.u8() / 255f }
            val ssx = c.fixed(false, 3, 5)
            val ssy = c.fixed(false, 3, 5)
            val esx = c.fixed(false, 3, 5)
            val esy = c.fixed(false, 3, 5)
            val extras =
                if (extended) {
                    readExtendedExtras(c, dataFlags, partSize)
                } else {
                    ExtendedPartExtras(0f, 0f, BLEND_SOURCE_ALPHA, BLEND_ONE_MINUS_SOURCE_ALPHA)
                } ?: return null
            return ParticleParams(
                sys.partFlags,
                sys.pattern,
                sys.maxAge,
                sys.startAge,
                sys.inner,
                sys.outer,
                sys.rate,
                sys.radius,
                sys.smin,
                sys.smax,
                sys.count,
                sys.av,
                sys.acc,
                sys.tex,
                sys.target,
                dataFlags,
                partMax,
                sc,
                ec,
                ssx,
                ssy,
                esx,
                esy,
                extras.startGlow,
                extras.endGlow,
                sys.crc,
                extras.blendFuncSource,
                extras.blendFuncDest,
            )
        }

        private fun readPartSize(
            c: Cursor,
            size: Int,
            extended: Boolean,
        ): Int? {
            if (!extended) return PART_DATA_SIZE
            val partSize = c.s32()
            // The block must fit inside the window the caller gave.
            val fits = partSize >= PART_DATA_SIZE && 4 + SYS_SIZE + 4 + partSize <= size
            return if (fits) partSize else null
        }

        private fun readExtendedExtras(
            c: Cursor,
            dataFlags: Long,
            partSize: Int,
        ): ExtendedPartExtras? {
            // The viewer's LLPartData::unpack accounting: glow and blend bytes are present
            // exactly when their flags say so, and any leftover byte makes the block invalid.
            val needGlow = dataFlags and DATA_GLOW != 0L
            val needBlend = dataFlags and DATA_BLEND != 0L
            val expectedBytes = (if (needGlow) 2 else 0) + (if (needBlend) 2 else 0)
            if (partSize - PART_DATA_SIZE != expectedBytes) return null
            val sg = if (needGlow) c.u8() / 255f else 0f
            val eg = if (needGlow) c.u8() / 255f else 0f
            val bfs = if (needBlend) c.u8() else BLEND_SOURCE_ALPHA
            val bfd = if (needBlend) c.u8() else BLEND_ONE_MINUS_SOURCE_ALPHA
            return ExtendedPartExtras(sg, eg, bfs, bfd)
        }
    }

    private class Cursor(
        val d: ByteArray,
        var pos: Int,
        val end: Int,
    ) {
        fun u8(): Int {
            if (pos >= end) throw IndexOutOfBoundsException()
            return d[pos++].toInt() and 0xFF
        }

        fun u16(): Int = u8() or (u8() shl 8)

        fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)

        fun s32(): Int = u32().toInt()

        fun uuid(): Uuid {
            var msb = 0L
            var lsb = 0L
            repeat(8) { msb = (msb shl 8) or u8().toLong() }
            repeat(8) { lsb = (lsb shl 8) or u8().toLong() }
            return Uuid(msb, lsb)
        }

        /** Fixed-point: signed values are stored offset by 2^intBits. */
        fun fixed(
            signed: Boolean,
            intBits: Int,
            fracBits: Int,
        ): Float {
            val total = intBits + fracBits + if (signed) 1 else 0
            val raw =
                if (total <= 8) {
                    u8()
                } else if (total <= 16) {
                    u16()
                } else {
                    u32().toInt()
                }
            var v = raw.toFloat() / (1 shl fracBits)
            if (signed) v -= (1 shl intBits).toFloat()
            return v
        }
    }

    private class Writer(
        val d: ByteArray,
    ) {
        var pos = 0

        fun u8(v: Int) {
            d[pos++] = (v and 0xFF).toByte()
        }

        fun u16(v: Int) {
            u8(v)
            u8(v shr 8)
        }

        fun u32(v: Long) {
            u16((v and 0xFFFF).toInt())
            u16((v shr 16).toInt())
        }

        fun s32(v: Int) = u32(v.toLong())

        fun uuid(u: Uuid) {
            for (i in 7 downTo 0) u8((u.mostSignificantBits shr (i * 8)).toInt())
            for (i in 7 downTo 0) u8((u.leastSignificantBits shr (i * 8)).toInt())
        }

        /** The inverse of [Cursor.fixed]: quantize to the same grid, clamped to the field's range as the viewer's packFixed clamps. */
        fun fixed(
            v: Float,
            signed: Boolean,
            intBits: Int,
            fracBits: Int,
        ) {
            val total = intBits + fracBits + if (signed) 1 else 0
            val shifted = if (signed) v + (1 shl intBits).toFloat() else v
            val raw =
                kotlin.math
                    .round(shifted * (1 shl fracBits))
                    .toInt()
                    .coerceIn(0, (1 shl total) - 1)
            when {
                total <= 8 -> u8(raw)
                total <= 16 -> u16(raw)
                else -> u32(raw.toLong())
            }
        }
    }
}

private fun Float.toU8(): Int =
    kotlin.math
        .round(this * 255f)
        .toInt()
        .coerceIn(0, 255)

/**
 * One live particle. The per-particle copies of the system's particle
 * data (lifetime, acceleration, flags, colours, scales, glow) are taken
 * at emission, as the viewer's LLViewerPart takes them: when a script
 * replaces the system mid-flight, particles already in the air keep
 * the data they were born with.
 */
class Particle(
    var x: Float,
    var y: Float,
    var z: Float,
    var vx: Float,
    var vy: Float,
    var vz: Float,
    var age: Float,
    val maxAge: Float,
    val dataFlags: Long,
    val accelX: Float,
    val accelY: Float,
    val accelZ: Float,
    val startColor: FloatArray,
    val endColor: FloatArray,
    val startScaleX: Float,
    val startScaleY: Float,
    val endScaleX: Float,
    val endScaleY: Float,
    val startGlow: Float,
    val endGlow: Float,
    val textureId: Uuid,
    val blendFuncSource: Int,
    val blendFuncDest: Int,
) {
    /** Offset from the source, for FOLLOW_SRC particles (the viewer's mPosOffset). */
    var offsetX = 0f
    var offsetY = 0f
    var offsetZ = 0f
}

/**
 * A particle ready to draw: position in region metres, RGBA 0..1, size
 * in metres, the interpolated glow, and the velocity (shells orient
 * FOLLOW_VELOCITY sprites along it and stretch beams/ribbons with it).
 * [textureId], the blend pair, [emissive] and [ribbon] come from the
 * source system — shells batch on them; [sourceId] is the source
 * object's local id, filled in by [ParticleScene] (0 from a bare
 * emitter), which is also the ribbon chain's grouping key.
 */
class ParticleSprite(
    val x: Float,
    val y: Float,
    val z: Float,
    val r: Float,
    val g: Float,
    val b: Float,
    val a: Float,
    val sizeX: Float,
    val sizeY: Float,
    val glow: Float = 0f,
    val vx: Float = 0f,
    val vy: Float = 0f,
    val vz: Float = 0f,
) {
    var textureId: Uuid = Uuid.ZERO
    var blendFuncSource: Int = ParticleParams.BLEND_SOURCE_ALPHA
    var blendFuncDest: Int = ParticleParams.BLEND_ONE_MINUS_SOURCE_ALPHA
    var emissive: Boolean = false
    var ribbon: Boolean = false
    var sourceId: Long = 0
}

/**
 * CPU simulation of one object's particle system, following the
 * official viewer's math: emission from LLViewerPartSourceScript
 * (indra/newview/llviewerpartsource.cpp, fetched 2026-11-29) and the
 * per-particle update from LLViewerPartGroup::updateParticles
 * (llviewerpartsim.cpp). The grid sends the parameters; the viewer is
 * responsible for emitting and moving particles.
 *
 * Viewer behaviour worth naming, because it is not the obvious one:
 * - The source emits from the moment it is seen; [ParticleParams.startAge]
 *   does not delay emission — it shortens the source's life. The source
 *   is exhausted once startAge + age exceeds [ParticleParams.maxAge]
 *   (when that is non-zero); particles already emitted live out their
 *   own ages regardless.
 * - The angular velocity rotates the emission frame of the angle
 *   patterns once per burst (and the frame resets to identity when the
 *   angular velocity is zero). DROP and EXPLODE directions are never
 *   rotated — not by the spin, and not by the source object's rotation;
 *   the viewer's LL_PART_SRC_OBJ_REL_MASK flag is defined but never applied
 *   by its particle code, so it is decoded and carried, not simulated.
 * - ANGLE / ANGLE_CONE directions start from +Z, tilt around X by a
 *   signed angle between the inner and outer angles, and — for the
 *   cone — spin around Z; without LL_PART_USE_NEW_ANGLE a deprecated extra
 *   tilt by the outer angle is applied on top. ANGLE_CONE_EMPTY has no
 *   branch in the viewer at all: like an unknown pattern it emits at
 *   the source with no velocity.
 * - FOLLOW_SRC and TARGET_LINEAR systems emit with a burst radius of
 *   zero (the viewer clears it on the first burst).
 * - A step's catch-up emission is capped at max(1 s, 10 × burstRate)
 *   of accumulated time, the viewer's clamp against hitch explosions.
 * - Wind is a gentle blend: each step moves a WIND particle's velocity
 *   10% × dt of the way toward the wind sampled at its position.
 * - Bounce mirrors the particle across the plane of the source's
 *   height and flips its vertical velocity at 0.75 strength.
 */
class ParticleEmitter(
    var params: ParticleParams,
    seed: Long = seedOrigin.elapsedNow().inWholeNanoseconds,
    private val maxLive: Int = 400,
) {
    // Seam #9 (§2 9c): kotlin.random.Random — a different sequence than
    // java.util.Random, invisible here (values feed particle jitter only;
    // tests assert counts/ranges, never exact values).
    private val rnd = Random(seed)
    private val live = ArrayList<Particle>()
    private var sinceBurst = 0f
    private var systemAge = 0f
    private var started = false
    private var stopped = false
    private var spin = Quat.IDENTITY
    val count: Int get() = live.size

    /** True once the source has outlived its system max age; live particles still finish their own ages. */
    val exhausted: Boolean get() = params.maxAge > 0f && params.startAge + systemAge > params.maxAge

    /** Stop emitting (the source object went away or lost its system); live particles finish their ages. */
    fun stopEmitting() {
        stopped = true
    }

    /** Restart the source's clock (the viewer does this when a replaced system changes max/start age). */
    fun resetTiming() {
        systemAge = 0f
        sinceBurst = 0f
        started = false
    }

    private fun rand() = rnd.nextFloat()

    /**
     * Advance by [dt] seconds; the emitter sits at [origin] with
     * orientation [rot]. [target] is the particle target's region
     * position (the target object's), or null when it cannot be
     * resolved — the viewer falls back to the source's own position
     * then. [windAt] samples the region wind at a position.
     */
    fun step(
        dt: Float,
        origin: Vec3,
        rot: Quat,
        target: Vec3? = null,
        windAt: (Vec3) -> Vec3 = { Vec3.ZERO },
    ) {
        if (dt <= 0f) return
        systemAge += dt
        if (!stopped && !exhausted) {
            emitPendingBursts(dt, origin, rot)
        }
        val tgt = target ?: origin
        var write = 0
        val count = live.size
        for (read in 0 until count) {
            val p = live[read]
            if (p.age + dt > p.maxAge) continue
            stepParticle(p, dt, origin, tgt, windAt)
            if (write != read) live[write] = p
            write++
        }
        for (i in count - 1 downTo write) {
            live.removeAt(i)
        }
    }

    private fun emitPendingBursts(
        dt: Float,
        origin: Vec3,
        rot: Quat,
    ) {
        // The viewer's burst loop, mirrored: time since the last burst batch, capped;
        // a burst fires while that time is strictly past the rate, and the very first step
        // bursts immediately — every burst, the first included, consumes one rate interval.
        val rate = params.burstRate.coerceAtLeast(0.01f)
        sinceBurst += dt
        val cap = max(1f, 10f * rate)
        if (sinceBurst > cap) sinceBurst = cap
        var firstRun = !started
        started = true
        while (sinceBurst > rate || firstRun) {
            firstRun = false
            burst(dt, origin, rot)
            sinceBurst -= rate
        }
        if (sinceBurst < 0f) sinceBurst = 0f
    }

    private fun burst(
        dt: Float,
        origin: Vec3,
        rot: Quat,
    ) {
        // The emission frame spins with the angular velocity, once per
        // burst batch (the viewer applies the frame dt of the update,
        // not the burst interval — mirrored here with the step's dt).
        val w = params.angularVelocity
        val mag = w.length()
        spin = if (mag > 0f) spin * Quat.aroundAxis(w * (1f / mag), dt * mag) else Quat.IDENTITY
        val radius = if (params.followSrc || params.targetLinear) 0f else params.burstRadius
        repeat(params.burstPartCount) {
            if (live.size >= maxLive) return
            emit(origin, rot, radius)
        }
    }

    private fun emit(
        origin: Vec3,
        rot: Quat,
        radius: Float,
    ) {
        val p = params
        val pos: Vec3
        val vel: Vec3
        when {
            p.pattern and ParticleParams.PATTERN_DROP != 0 -> {
                pos = origin
                vel = Vec3.ZERO
            }
            p.pattern and ParticleParams.PATTERN_EXPLODE != 0 -> {
                val dir = explodeDir()
                pos = origin + dir * radius
                vel = dir * (p.burstSpeedMin + rand() * (p.burstSpeedMax - p.burstSpeedMin))
            }
            p.pattern and (ParticleParams.PATTERN_ANGLE or ParticleParams.PATTERN_ANGLE_CONE) != 0 -> {
                var angle = p.innerAngle + rand() * (p.outerAngle - p.innerAngle)
                if (rand() < 0.5f) angle = -angle
                var dir = Quat.aroundAxis(Vec3(1f, 0f, 0f), angle).rotate(Vec3(0f, 0f, 1f))
                if (p.pattern and ParticleParams.PATTERN_ANGLE_CONE != 0) {
                    dir = Quat.aroundAxis(Vec3(0f, 0f, 1f), rand() * 4f * PI.toFloat()).rotate(dir)
                }
                if (!p.useNewAngle) dir = Quat.aroundAxis(Vec3(1f, 0f, 0f), p.outerAngle).rotate(dir)
                dir = spin.rotate(rot.rotate(dir))
                pos = origin + dir * radius
                vel = dir * (p.burstSpeedMin + rand() * (p.burstSpeedMax - p.burstSpeedMin))
            }
            else -> {
                pos = origin
                vel = Vec3.ZERO
            }
        }
        live +=
            Particle(
                pos.x,
                pos.y,
                pos.z,
                vel.x,
                vel.y,
                vel.z,
                0f,
                p.partMaxAge,
                p.dataFlags,
                p.partAcceleration.x,
                p.partAcceleration.y,
                p.partAcceleration.z,
                p.startColor.copyOf(),
                p.endColor.copyOf(),
                p.startScaleX,
                p.startScaleY,
                p.endScaleX,
                p.endScaleY,
                p.startGlow,
                p.endGlow,
                p.textureId,
                p.blendFuncSource,
                p.blendFuncDest,
            )
    }

    /** A random unit vector, rejection-sampled from the unit ball the way the viewer samples it. */
    private fun explodeDir(): Vec3 {
        while (true) {
            val v = Vec3(rand() * 2 - 1, rand() * 2 - 1, rand() * 2 - 1)
            val m2 = v.dot(v)
            if (m2 <= 1f && m2 >= 0.01f) return v * (1f / sqrt(m2))
        }
    }

    internal fun appendSprites(
        out: MutableList<ParticleSprite>,
        sourceId: Long = 0L,
        maxTotal: Int = Int.MAX_VALUE,
    ) {
        val remaining = maxTotal - out.size
        if (remaining <= 0) return
        val n = live.size.coerceAtMost(remaining)
        for (i in 0 until n) {
            val p = live[i]
            val t = (p.age / p.maxAge.coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            val flags = p.dataFlags
            val sc = p.startColor
            val r: Float
            val g: Float
            val b: Float
            val a: Float
            if (flags and 0x001L != 0L) {
                val ec = p.endColor
                r = sc[0] + (ec[0] - sc[0]) * t
                g = sc[1] + (ec[1] - sc[1]) * t
                b = sc[2] + (ec[2] - sc[2]) * t
                a = sc[3] + (ec[3] - sc[3]) * t
            } else {
                r = sc[0]
                g = sc[1]
                b = sc[2]
                a = sc[3]
            }
            val sizeX: Float
            val sizeY: Float
            if (flags and 0x002L != 0L) {
                sizeX = p.startScaleX + (p.endScaleX - p.startScaleX) * t
                sizeY = p.startScaleY + (p.endScaleY - p.startScaleY) * t
            } else {
                sizeX = p.startScaleX
                sizeY = p.startScaleY
            }
            val sprite =
                ParticleSprite(
                    p.x,
                    p.y,
                    p.z,
                    r,
                    g,
                    b,
                    a,
                    sizeX,
                    sizeY,
                    p.startGlow + (p.endGlow - p.startGlow) * t,
                    p.vx,
                    p.vy,
                    p.vz,
                )
            sprite.textureId = p.textureId
            sprite.blendFuncSource = p.blendFuncSource
            sprite.blendFuncDest = p.blendFuncDest
            sprite.emissive = flags and 0x100L != 0L
            sprite.ribbon = flags and 0x400L != 0L
            sprite.sourceId = sourceId
            out.add(sprite)
        }
    }

    fun sprites(): List<ParticleSprite> {
        val out = ArrayList<ParticleSprite>(live.size)
        appendSprites(out)
        return out
    }
}

private const val PART_FLAG_BOUNCE = 0x004L
private const val PART_FLAG_WIND = 0x008L
private const val PART_FLAG_FOLLOW_SRC = 0x010L
private const val PART_FLAG_TARGET_POS = 0x040L
private const val PART_FLAG_TARGET_LINEAR = 0x080L
private const val WIND_BLEND_RATE = 0.1f
private const val TARGET_STEER_CLAMP = 0.1f
private const val TARGET_STEER_GAIN = 5f
private const val HALF_ACCEL_FACTOR = 0.5f
private const val BOUNCE_RESTITUTION = -0.75f

private fun stepParticle(
    p: Particle,
    dt: Float,
    origin: Vec3,
    tgt: Vec3,
    windAt: (Vec3) -> Vec3,
) {
    val ageBefore = p.age
    p.age = ageBefore + dt
    val flags = p.dataFlags
    if (flags and PART_FLAG_FOLLOW_SRC != 0L) {
        p.x = origin.x + p.offsetX
        p.y = origin.y + p.offsetY
        p.z = origin.z + p.offsetZ
    }
    if (flags and PART_FLAG_WIND != 0L) {
        val windK = WIND_BLEND_RATE * dt
        val windOneMinusK = 1f - windK
        val w = windAt(Vec3(p.x, p.y, p.z))
        p.vx = p.vx * windOneMinusK + w.x * windK
        p.vy = p.vy * windOneMinusK + w.y * windK
        p.vz = p.vz * windOneMinusK + w.z * windK
    }
    if (flags and PART_FLAG_TARGET_POS != 0L) {
        val remaining = p.maxAge - ageBefore
        if (remaining > 0f) {
            val s = (dt / remaining).coerceIn(0f, TARGET_STEER_CLAMP) * TARGET_STEER_GAIN
            val oneMinusS = 1f - s
            val invRemaining = 1f / remaining
            p.vx = p.vx * oneMinusS + (tgt.x - p.x) * invRemaining * s
            p.vy = p.vy * oneMinusS + (tgt.y - p.y) * invRemaining * s
            p.vz = p.vz * oneMinusS + (tgt.z - p.z) * invRemaining * s
        }
    }
    integrateParticleMotion(p, dt, origin, tgt)
}

private fun integrateParticleMotion(
    p: Particle,
    dt: Float,
    origin: Vec3,
    tgt: Vec3,
) {
    val flags = p.dataFlags
    val ox = origin.x
    val oy = origin.y
    val oz = origin.z
    if (flags and PART_FLAG_TARGET_LINEAR != 0L) {
        val dtx = tgt.x - ox
        val dty = tgt.y - oy
        val dtz = tgt.z - oz
        val frac = if (p.maxAge > 0f) p.age / p.maxAge else 1f
        p.x = ox + dtx * frac
        p.y = oy + dty * frac
        p.z = oz + dtz * frac
        p.vx = dtx
        p.vy = dty
        p.vz = dtz
    } else {
        val halfDt2 = HALF_ACCEL_FACTOR * dt * dt
        p.x += p.vx * dt + p.accelX * halfDt2
        p.y += p.vy * dt + p.accelY * halfDt2
        p.z += p.vz * dt + p.accelZ * halfDt2
        p.vx += p.accelX * dt
        p.vy += p.accelY * dt
        p.vz += p.accelZ * dt
    }
    if (flags and PART_FLAG_BOUNCE != 0L && p.z < oz) {
        p.z -= 2f * (p.z - oz)
        p.vz *= BOUNCE_RESTITUTION
    }
    if (flags and PART_FLAG_FOLLOW_SRC != 0L) {
        p.offsetX = p.x - ox
        p.offsetY = p.y - oy
        p.offsetZ = p.z - oz
    }
}
